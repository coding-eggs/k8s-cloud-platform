package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppGpuRequest;
import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.View;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.chart.ClusterScopeIndex;
import com.coding.k8sserver.chart.ManifestInspector;
import com.coding.k8sserver.chart.Scope;
import com.coding.k8sserver.chart.ScopeResolver;
import com.coding.k8sserver.chart.Violation;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.helm.HelmValuesFile;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 逐节点渲染 + 合并 + 静态检查。只做事实与边界，不读平台台账。
 *
 * <p>为什么合并成单份 manifest：apply 走一次 SSA（fieldManager=platform-app），局部失败时平台台账与
 * 集群状态更容易对齐；prune 的差集计算也只有一处。
 */
@Slf4j
@Service
public class AppRenderService {

    private static final String WORKLOAD_CHART_VERSION = "1.0.0";

    private static final YAMLMapper YAML = YAMLMapper.builder().build();

    private final HelmRunner helm;
    private final ChartBundle charts;
    private final ClusterScopeIndex scopes;
    private final AppGpuRelease gpu;
    private final TenantSchedulingGuard scheduling;

    public AppRenderService(HelmRunner helm, ChartBundle charts,
                            ClusterScopeIndex scopes, AppGpuRelease gpu,
                            TenantSchedulingGuard scheduling) {
        this.helm = helm;
        this.charts = charts;
        this.scopes = scopes;
        this.gpu = gpu;
        this.scheduling = scheduling;
    }

    /**
     * 先检查本次发布的节点，再合并未参与发布的线上对象，供后续计算资源差集。
     *
     * @param req 本次渲染的节点、注入参数及局部发布时需保留的线上清单
     * @return 按渲染和合并顺序收集的清单、对象引用及问题
     */
    public AppRenderResultDTO render(AppRenderRequestDTO req) {
        RenderContext context = new RenderContext();
        try {
            // 服务和后台进程共用同一版本的工作负载模板，每次请求只定位一次目录。
            Path chartDir = charts.chartDir("app", "workload", WORKLOAD_CHART_VERSION);
            List<AppNodeDTO> nodes = req.getSpec() == null || req.getSpec().getNodes() == null
                    ? List.of() : req.getSpec().getNodes();
            for (AppNodeDTO node : nodes) {
                // 节点类型不支持或 Helm 返回失败时记下问题，继续渲染下一个节点。
                List<String> documents = renderWorkload(req, node, chartDir, context);
                // 先检查目标命名空间，再按资源类型和名称去重，保留首次通过检查的对象。
                collectRenderedObjects(documents, node.getKey(), req.getNamespace(), context);
            }
            if (context.quota != null) {
                // 仅汇总本次渲染的清单，未参与发布的线上对象此时还未合入。
                gpu.check(req.getClusterId(), req.getContext().tenantId(), context.manifest(), context.quota);
            }
        } catch (BusinessValidationException invalid) {
            // 应用表单、调度和 GPU 校验会直接给出需要修改的字段和限制。
            context.problems.add(AppProblemDTO.error(null, invalid.getMessage()));
        } catch (RuntimeException e) {
            // 运行时异常中止后续节点，但已收集的文档仍需检查，保留服务也要核对。
            log.warn("应用渲染中断", FailureDiagnostics.diagnostic(e));
            String message = FailureDiagnostics.businessMessage(e, "应用渲染失败，请检查模板和集群配置");
            context.problems.add(AppProblemDTO.error(null, message));
        }

        // 静态检查只针对本次发布的资源，问题按发现顺序追加。
        inspectManifest(req, context);
        // 将未发布的服务及其灰度节点一并纳入最终清单，避免被当成待删除资源。
        mergeRetainedObjects(req, context);

        AppRenderResultDTO out = new AppRenderResultDTO();
        out.setManifest(context.manifest());
        out.setObjects(context.refs);
        out.setProblems(context.problems);
        return out;
    }

    /** 组装单个节点的参数并在本地渲染。失败结果记入问题列表，运行时异常交给入口处理。 */
    private List<String> renderWorkload(AppRenderRequestDTO req, AppNodeDTO node, Path chartDir,
                                        RenderContext context) {
        if (!"SERVICE".equals(node.getKind()) && !"WORKER".equals(node.getKind())) {
            context.problems.add(AppProblemDTO.error(node.getKey(), "不支持的节点类型：" + node.getKind()));
            return List.of();
        }
        // 只取当前节点的注入项，稳定版本和灰度版本使用各自的节点键。
        List<AppInjectDTO> inject = req.getInjectByNode() == null ? List.of()
                : req.getInjectByNode().getOrDefault(node.getKey(), List.of());
        // 首次遇到 GPU 节点时读取命名空间额度，同一请求中的后续节点复用该结果。
        AppGpuRequest selection = AppGpuRequest.from(node.getParams() == null ? Map.of() : node.getParams());
        if (selection != null && context.quota == null) {
            context.quota = gpu.quota(req.getClusterId(), req.getNamespace());
        }
        // 各节点仍按自己的规格取获批条目，CPU 节点不带 GPU 参数。
        GpuNamespaceQuota.Row row = selection == null ? null : AppGpuRelease.approved(context.quota, selection.specId());
        // 将注入项和获批规格合入模板，未指定发布版本号时沿用 0。
        Map<String, Object> chartValues = AppWorkloadValues.build(req.getAppId(), req.getAppSlug(),
                req.getRevision() == null ? 0 : req.getRevision(), node, inject, row);
        @SuppressWarnings("unchecked")
        Map<String, Object> workload = (Map<String, Object>) chartValues.get("workload");
        // 校验组装后的调度参数，拒绝时不创建文件，也不启动 Helm。
        scheduling.validateApplication(req.getClusterId(), workload);

        // 参数完全写入后接管临时文件，写入失败时由创建方清理。
        Path values = writeValues(chartValues);
        HelmResult rendered;
        try {
            // 本地渲染只生成 YAML，不写入集群。
            rendered = helm.renderLocal(chartDir, values, req.getNamespace());
        } finally {
            // 每个节点独立清理已取得路径的文件，Helm 抛出异常时也执行。
            HelmValuesFile.delete(values);
        }
        if (!rendered.ok()) {
            context.problems.add(AppProblemDTO.error(node.getKey(), rendered.failureMessage("渲染失败")));
            return List.of();
        }
        // 即使 Helm 正常退出，某个已选节点没有产生资源也必须阻断，避免旧资源被差集清理。
        List<String> documents = split(rendered.output());
        if (documents.isEmpty()) {
            context.problems.add(AppProblemDTO.error(node.getKey(), "渲染结果未包含有效资源"));
        }
        return documents;
    }

    /** 新对象必须显式声明目标命名空间，避免写入位置与健康检查位置不一致。 */
    private static void collectRenderedObjects(List<String> documents, String key, String namespace,
                                               RenderContext context) {
        for (String doc : documents) {
            // 同一份 YAML 的对象引用与显式命名空间共用解析结果，清单仍保留原文。
            JsonNode root = readDocument(doc);
            AppObjectRefDTO ref = refOf(root, namespace);
            if (ref == null) {
                // 不能让损坏的对象在静态检查前消失，也不能把 YAML 或解析器原始错误回显给用户。
                context.problems.add(AppProblemDTO.error(key, "渲染文档无效或缺少 kind、metadata.name"));
                continue;
            }
            String id = ref.getKind() + "/" + ref.getName();
            // 引用里的命名空间可能来自默认值，不能代替原文中的显式声明。
            if (!Objects.equals(namespace, declaredNamespace(root))) {
                context.problems.add(AppProblemDTO.error(key, "渲染结果未声明目标命名空间 " + namespace + "：" + id));
                continue;
            }
            if (ref.getApiVersion().isBlank()) {
                context.problems.add(AppProblemDTO.error(key, "渲染文档缺少 apiVersion"));
                continue;
            }
            if (!context.seen.add(id)) {
                context.problems.add(AppProblemDTO.error(key, "对象名冲突（两个节点生成了同一个对象）：" + id));
                continue;
            }
            context.addDocument(doc, ref);
        }
    }

    /** 按目标集群的资源作用域严格检查本次渲染的清单，保留阻断和警告的区别。 */
    private void inspectManifest(AppRenderRequestDTO req, RenderContext context) {
        // 先取得集群的作用域索引，再检查跨命名空间、集群级对象和 Helm hook。
        for (Violation violation : ManifestInspector.inspect(context.manifest(), req.getNamespace(), true,
                resolver(req.getClusterId()))) {
            context.problems.add(problemFrom(violation));
        }
    }

    /** 沿用线上原文，只有找到有效的工作负载才能确认服务已保留。 */
    private static void mergeRetainedObjects(AppRenderRequestDTO req, RenderContext context) {
        Set<String> retained = req.getRetainedNodes();
        if (retained == null || retained.isEmpty()) {
            return;
        }
        Set<String> missing = new LinkedHashSet<>(retained);
        // 旧对象按线上清单顺序追加。缺少标签时无法判定其归属，停止遍历。
        for (String doc : split(req.getPreviousManifest())) {
            // 旧清单也可能损坏。仅报告阻断原因，不能把解析器异常中的配置片段带给用户。
            JsonNode root = readDocument(doc);
            if (root == null) {
                context.problems.add(AppProblemDTO.error(null, "线上清单无法解析，请核对后重新发布"));
                break;
            }
            String key = nodeKey(root);
            if (key.isBlank()) {
                context.problems.add(AppProblemDTO.error(null, "线上对象缺少服务标签，无法安全地局部发布，请勾选全部服务"));
                break;
            }
            if (!retained.contains(key)) {
                continue;
            }
            // 旧对象沿用目标命名空间作为缺省值，与新对象共用同一份重名检查集合。
            AppObjectRefDTO ref = refOf(root, req.getNamespace());
            if (ref == null || ref.getApiVersion().isBlank() || !req.getNamespace().equals(ref.getNamespace())
                    || !context.seen.add(ref.getKind() + "/" + ref.getName())) {
                context.problems.add(AppProblemDTO.error(key, "服务 " + key + " 的线上对象无效或与本次发布重名"));
                continue;
            }
            if ("Deployment".equals(ref.getKind()) || "StatefulSet".equals(ref.getKind())) {
                missing.remove(key);
            }
            // 发布执行器根据此标记核对保留节点，健康检查跳过这些旧对象。
            ref.setRetainedNode(key);
            context.addDocument(doc, ref);
        }
        if (!missing.isEmpty()) {
            context.problems.add(AppProblemDTO.error(null, "线上清单缺少服务 " + String.join("、", missing)
                    + "，请一并勾选后重新发布"));
        }
    }

    /** 仅在一次渲染内共享 GPU 额度、对象去重记录和按收集顺序返回的结果。 */
    private static final class RenderContext {
        private final List<AppProblemDTO> problems = new ArrayList<>();
        private final List<String> docs = new ArrayList<>();
        private final List<AppObjectRefDTO> refs = new ArrayList<>();
        private final Set<String> seen = new LinkedHashSet<>();
        private View quota;

        private void addDocument(String doc, AppObjectRefDTO ref) {
            docs.add(doc);
            refs.add(ref);
        }

        private String manifest() {
            return String.join("\n---\n", docs);
        }
    }

    /** 没有 scope 索引时（单测）一律按命名空间级处理，避免把每份清单都判成集群级。 */
    private ScopeResolver resolver(String clusterId) {
        return scopes == null ? (apiVersion, kind) -> Scope.NAMESPACED : scopes.forCluster(clusterId);
    }

    /** 把静态检查的 Violation 归一到 AppProblemDTO：BLOCK → ERROR，其余 → WARN。 */
    static AppProblemDTO problemFrom(Violation v) {
        AppProblemDTO p = new AppProblemDTO();
        p.setSeverity(Violation.BLOCK.equals(v.severity()) ? "ERROR" : "WARN");
        p.setMessage(v.object() + "：" + v.message());
        return p;
    }

    /** 按 YAML 文档分隔符切分，统一首尾空白，不重新序列化文档内容。 */
    static List<String> split(String manifest) {
        List<String> out = new ArrayList<>();
        if (manifest == null) {
            return out;
        }
        for (String doc : manifest.split("(?m)^---(?:[ \\t]+#.*)?[ \\t]*$")) {
            // 纯注释或空白段不代表资源，保留实际文档中的 Helm 来源注释。
            if (doc.lines().anyMatch(line -> !line.isBlank() && !line.stripLeading().startsWith("#"))) {
                out.add(doc.strip() + "\n");
            }
        }
        return out;
    }

    /** 解析失败返回空引用，由收集方生成脱敏阻断错误。旧清单的标签解析仍独立执行。 */
    private static JsonNode readDocument(String doc) {
        try {
            return YAML.readTree(doc);
        } catch (RuntimeException e) {
            return null;
        }
    }

    static AppObjectRefDTO refOf(String doc, String fallbackNamespace) {
        // 保留旧对象时，文档未声明命名空间就沿用请求指定的值。
        return refOf(readDocument(doc), fallbackNamespace);
    }

    private static AppObjectRefDTO refOf(JsonNode root, String fallbackNamespace) {
        if (root == null || !root.path("kind").isString() || root.path("kind").asString().isBlank()) {
            return null;
        }
        JsonNode name = root.path("metadata").path("name");
        if (!name.isString() || name.asString().isBlank()) {
            return null;
        }
        AppObjectRefDTO ref = new AppObjectRefDTO();
        JsonNode apiVersion = root.path("apiVersion");
        ref.setApiVersion(apiVersion.isString() ? apiVersion.asString() : "");
        ref.setKind(root.path("kind").asString(""));
        ref.setName(name.asString());
        ref.setNamespace(root.path("metadata").path("namespace").asString(fallbackNamespace));
        return ref;
    }

    /** 按服务标签识别局部发布时沿用的旧对象，缺失标签时返回空串。 */
    static String nodeKey(String doc) {
        return nodeKey(YAML.readTree(doc));
    }

    private static String nodeKey(JsonNode root) {
        return root.path("metadata").path("labels").path("platform.coding/app-node").asString("");
    }

    /** 只读取文档显式声明的命名空间，不回落到请求的目标命名空间。 */
    static String declaredNamespace(String doc) {
        return declaredNamespace(readDocument(doc));
    }

    private static String declaredNamespace(JsonNode root) {
        if (root == null) {
            return null;
        }
        try {
            JsonNode ns = root.path("metadata").path("namespace");
            return ns.isString() && !ns.asString().isBlank() ? ns.asString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Path writeValues(Map<String, Object> values) {
        try {
            return HelmValuesFile.write("app-values-", YAML.writeValueAsString(values));
        } catch (Exception e) {
            // 文件清理和内部诊断需要原始原因。外层只保存固定业务提示并脱敏记录。
            throw new CloudPlatformException(EnumResponseType.ERROR.getCode(), "写入应用临时 values 文件失败", e);
        }
    }

}
