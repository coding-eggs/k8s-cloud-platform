package com.coding.k8sserver.app;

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
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.nio.file.Files;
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

    /** 逐节点渲染应用资源并合并清单。 */
    public AppRenderResultDTO render(AppRenderRequestDTO req) {
        List<AppProblemDTO> problems = new ArrayList<>();
        List<String> docs = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        Path values = null;
        // 退出渲染流程时清除本次生成的临时参数文件，失败路径也执行清理。
        try {
            Path chartDir = charts.chartDir("app", "workload", WORKLOAD_CHART_VERSION);
            List<AppNodeDTO> nodes = req.getSpec() == null || req.getSpec().getNodes() == null
                    ? List.of() : req.getSpec().getNodes();
            View quota = null;
            for (AppNodeDTO node : nodes) {
                if (!"SERVICE".equals(node.getKind()) && !"WORKER".equals(node.getKind())) {
                    problems.add(AppProblemDTO.error(node.getKey(), "不支持的节点类型：" + node.getKind()));
                    continue;
                }
                List<AppInjectDTO> inject =
                        req.getInjectByNode() == null ? List.of()
                                : req.getInjectByNode().getOrDefault(node.getKey(), List.of());
                AppGpuRequest selection = AppGpuRequest.from(node.getParams() == null ? Map.of() : node.getParams());
                if (selection != null && quota == null) {
                    quota = gpu.quota(req.getClusterId(), req.getNamespace());
                }
                GpuNamespaceQuota.Row row =
                        selection == null ? null : AppGpuRelease.approved(quota, selection.specId());
                Map<String, Object> chartValues = AppWorkloadValues.build(req.getAppId(), req.getAppSlug(),
                        req.getRevision() == null ? 0 : req.getRevision(), node, inject, row);
                @SuppressWarnings("unchecked")
                Map<String, Object> workload = (Map<String, Object>) chartValues.get("workload");
                scheduling.validateApplication(req.getClusterId(), workload);
                values = writeValues(chartValues);
                HelmResult rendered;
                // 退出渲染流程时清除本次生成的临时参数文件，失败路径也执行清理。
                try {
                    rendered = helm.renderLocal(chartDir, values, req.getNamespace());
                } finally {
                    deleteQuietly(values);   // 每个节点都要删，否则 20 节点会在 /tmp 留 19 份 values
                    values = null;
                }
                if (!rendered.ok()) {
                    problems.add(AppProblemDTO.error(node.getKey(), "渲染失败：" + rendered.output()));
                    continue;
                }
                for (String doc : split(rendered.output())) {
                    AppObjectRefDTO ref = refOf(doc, req.getNamespace());
                    if (ref == null) {
                        continue;
                    }
                    String id = ref.getKind() + "/" + ref.getName();
                    // 清单没写 namespace 的对象不会落进目标命名空间（apply 不带默认命名空间），
                    // 健康检查却去目标命名空间找，发布永远卡在 HEALTH
                    if (!Objects.equals(req.getNamespace(), declaredNamespace(doc))) {
                        problems.add(AppProblemDTO.error(node.getKey(),
                                "渲染结果未声明目标命名空间 " + req.getNamespace() + "：" + id));
                        continue;
                    }
                    if (!seen.add(id)) {
                        problems.add(AppProblemDTO.error(node.getKey(),
                                "对象名冲突（两个节点生成了同一个对象）：" + id));
                        continue;
                    }
                    docs.add(doc);
                }
            }
            if (quota != null) {
                gpu.check(req.getClusterId(), req.getContext().tenantId(), String.join("\n---\n", docs), quota);
            }
        } catch (RuntimeException e) {
            problems.add(AppProblemDTO.error(null, e.getMessage()));
        } finally {
            deleteQuietly(values);
        }

        String manifest = String.join("\n---\n", docs);
        for (Violation v : ManifestInspector.inspect(manifest, req.getNamespace(), true,
                resolver(req.getClusterId()))) {
            problems.add(problemFrom(v));
        }
        AppRenderResultDTO out = new AppRenderResultDTO();
        ArrayList<AppObjectRefDTO> refs = new ArrayList<>(docs.stream().map(d -> refOf(d, req.getNamespace()))
                .filter(Objects::nonNull).toList());
        // 未参与本次发布的服务沿用线上原文，不能让它们落入后续的删除差集。
        if (req.getRetainedNodes() != null && !req.getRetainedNodes().isEmpty()) {
            LinkedHashSet<String> missing = new LinkedHashSet<>(req.getRetainedNodes());
            for (String doc : split(req.getPreviousManifest())) {
                String key = nodeKey(doc);
                if (key.isBlank()) {
                    problems.add(AppProblemDTO.error(null, "线上对象缺少服务标签，无法安全地局部发布，请勾选全部服务"));
                    break;
                }
                if (!req.getRetainedNodes().contains(key)) {
                    continue;
                }
                AppObjectRefDTO ref = refOf(doc, req.getNamespace());
                if (ref == null || !req.getNamespace().equals(ref.getNamespace())
                        || !seen.add(ref.getKind() + "/" + ref.getName())) {
                    problems.add(AppProblemDTO.error(key, "服务 " + key + " 的线上对象无效或与本次发布重名"));
                    continue;
                }
                if ("Deployment".equals(ref.getKind()) || "StatefulSet".equals(ref.getKind())) {
                    missing.remove(key);
                }
                ref.setRetainedNode(key);
                refs.add(ref);
                docs.add(doc);
            }
            if (!missing.isEmpty()) {
                problems.add(AppProblemDTO.error(null, "线上清单缺少服务 " + String.join("、", missing)
                        + "，请一并勾选后重新发布"));
            }
        }
        out.setManifest(String.join("\n---\n", docs));
        out.setObjects(refs);
        out.setProblems(problems);
        return out;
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

    static List<String> split(String manifest) {
        List<String> out = new ArrayList<>();
        if (manifest == null) {
            return out;
        }
        for (String doc : manifest.split("(?m)^---[ \\t]*$")) {
            if (!doc.isBlank()) {
                out.add(doc.strip() + "\n");
            }
        }
        return out;
    }

    static AppObjectRefDTO refOf(String doc, String fallbackNamespace) {
        JsonNode root;
        try {
            root = YAML.readTree(doc);
        } catch (RuntimeException e) {
            return null;
        }
        if (root == null || root.isNull() || root.isMissingNode()
                || !root.has("kind") || !root.has("metadata")) {
            return null;
        }
        AppObjectRefDTO ref = new AppObjectRefDTO();
        ref.setApiVersion(root.path("apiVersion").asString(""));
        ref.setKind(root.path("kind").asString(""));
        ref.setName(root.path("metadata").path("name").asString(""));
        ref.setNamespace(root.path("metadata").path("namespace").asString(fallbackNamespace));
        return ref;
    }

    /** 文档自己写的 metadata.namespace；没写返回 null（refOf 会回落到请求的命名空间，这里不回落）。 */
    static String nodeKey(String doc) {
        return YAML.readTree(doc).path("metadata").path("labels").path("platform.coding/app-node").asString("");
    }

    static String declaredNamespace(String doc) {
        try {
            JsonNode ns = YAML.readTree(doc).path("metadata").path("namespace");
            return ns.isString() && !ns.asString().isBlank() ? ns.asString() : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Path writeValues(Map<String, Object> values) {
        try {
            Path f = Files.createTempFile("app-values-", ".yaml");
            Files.writeString(f, YAML.writeValueAsString(values));
            return f;
        } catch (Exception e) {
            throw new IllegalStateException("写临时 values 失败", e);
        }
    }

    private static void deleteQuietly(Path p) {
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (Exception ignored) {
            // 临时文件清不掉不影响渲染结果
        }
    }
}
