package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.image.ImageRewriter;
import com.coding.common.models.k8s.ReplicaAvailability;
import com.coding.common.models.middleware.MiddlewareOperatorResources;
import com.coding.common.models.middleware.MiddlewareOperatorResources.ReleaseState;
import com.coding.common.models.middleware.MiddlewareOperatorStatusDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ChartImageOverlay;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.helm.HelmValuesFile;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 中间件 Operator 的安装与状态判定。
 *
 * <p>安装：helm {@code upgrade --install}（幂等），release = {@code platform-middleware-<code>}，
 * 命名空间 {@code platform-middleware-system}（Helm 自带 {@code --create-namespace}）。
 * values 来自 {@link MiddlewareOperatorCatalog.Entry#helmValues()}——Percona/Strimzi 必须显式
 * 打开"监听全部命名空间"，否则租户命名空间里的实例 CR 不会被 reconcile。
 *
 * <p><b>状态判定不看标签</b>：不同的 Operator chart 给自身 Deployment 打的标签各不相同
 * （Strimzi 用 {@code release:}，ECK 甚至是 StatefulSet）。这里改为解析本 release 的
 * {@code helm get manifest}，取出其中的 Deployment / StatefulSet 逐个判就绪 —— chart 无关且可靠。
 */
@Slf4j
@Component
public class MiddlewareOperatorInstaller {

    private static final YAMLMapper YAML = YAMLMapper.builder().build();

    private final HelmRunner helm;
    private final ChartBundle charts;
    private final KubernetesClientFactory clients;
    private final MiddlewareOperatorCatalog catalog;

    public MiddlewareOperatorInstaller(HelmRunner helm, ChartBundle charts,
                                       KubernetesClientFactory clients,
                                       MiddlewareOperatorCatalog catalog) {
        this.helm = helm;
        this.charts = charts;
        this.clients = clients;
        this.catalog = catalog;
    }

    /**
     * 安装中间件 Operator 并处理对应的发布配置。
     *
     * @param clusterId 目标集群标识
     * @param code 在目录中定位 Operator 定义的中间件产品编码
     */
    public MiddlewareOperatorStatusDTO install(String clusterId, String code) {
        return install(clusterId, code, null, null);
    }

    /**
     * 安装中间件 Operator 并处理对应的发布配置。
     *
     * @param clusterId 目标集群标识
     * @param code 在目录中定位 Operator 定义的中间件产品编码
     * @param imageRegistryHost 镜像地址改写所用的仓库主机，留空时跳过改写
     * @param imageRegistryProject 镜像改写的目标仓库项目
     */
    public MiddlewareOperatorStatusDTO install(String clusterId, String code,
                                               String imageRegistryHost, String imageRegistryProject) {
        installHelm(clusterId, code, imageRegistryHost, imageRegistryProject);
        // Helm 执行成功后再核对 CRD 和工作负载，返回实际安装状态。
        return status(clusterId, code);
    }

    /** 只做 helm 安装（拆出来是为了单测能避开 fabric8 的深度 mock）。 */
    void installHelm(String clusterId, String code) {
        installHelm(clusterId, code, null, null);
    }

    /** 组装 Operator 安装参数并调用 Helm。 */
    void installHelm(String clusterId, String code, String imageRegistryHost, String imageRegistryProject) {
        // 从平台目录取得目标 Operator 对应的 Chart 版本和必要 CRD。
        MiddlewareOperatorCatalog.Entry entry = catalog.require(code);
        // 在安装前检查已有 CRD 的发布归属，避免覆盖其他发布管理的定义。
        assertCrdsNotForeign(clusterId, entry);
        // 安装包路径由产品和目录中的版本共同确定，镜像改写和 Helm 安装共用这份 Chart。
        Path chartDir = charts.chartDir("middleware", entry.code(), entry.chartVersion());
        Path values;
        try {
            // 镜像改写成功后才创建文件，路径交给安装流程前的写入异常由创建方清理。
            String content = operatorValues(chartDir, entry, imageRegistryHost, imageRegistryProject);
            values = HelmValuesFile.write("mw-operator-", content);
        } catch (IOException e) {
            log.warn("中间件 Operator {} 临时参数写入失败，异常类型 {}", code, e.getClass().getSimpleName());
            throw new CloudPlatformException(EnumResponseType.ERROR, "无法写入临时安装参数");
        }
        // 安装命令结束后清理临时 values 文件，异常退出时也执行。
        try {
            String kubeconfig = clients.adminKubeconfig(clusterId);
            // 将 Operator 安装到固定命名空间，发布名按产品生成，供后续归属检查使用。
            HelmResult r = helm.apply(kubeconfig, chartDir, values,
                    MiddlewareOperatorCatalog.releaseName(code), MiddlewareOperatorCatalog.NAMESPACE,
                    new HelmRunner.InstallOptions(false, false,
                            Map.of("platform.coding/managed-by", "middleware-operator")));
            if (!r.ok()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "Operator 安装失败：" + tail(r.output()));
            }
        } finally {
            HelmValuesFile.delete(values);
        }
    }

    /**
     * Operator 的 values：目录里那份 + （可选）镜像改写 overlay。
     *
     * <p>Operator chart 的 values 里也带着 **workload 镜像**（如 RabbitMQ 的 {@code rabbitmqImage}、
     * cnpg 的镜像），只改 CR 里的镜像不够 —— 那些 Pod 由 operator 自己按默认镜像创建。
     * overlay 以**最低优先级**并入（平台显式写的 values 仍然优先）。
     */
    String operatorValues(Path chartDir, MiddlewareOperatorCatalog.Entry entry,
                          String imageRegistryHost, String imageRegistryProject) {
        String base = entry.helmValues() == null ? "" : entry.helmValues();
        // 启用开关只有 host：project 为空是**常态**（「一个上游一个项目」，项目名就是上游主机，
        // 见 ImageReference.mirror）。早先要求 project 也非空，于是空白 project 下这里直接 return
        // base —— 中间件 operator 的镜像全部没改写，装出来还是从 docker.io 拉（2026-10-29 审计发现）
        if (imageRegistryHost == null || imageRegistryHost.isBlank()) {
            return base;
        }
        try {
            Map<String, Object> overlay = ChartImageOverlay.of(chartDir, imageRegistryHost, imageRegistryProject);
            // 平台显式写的 values 里也可能带镜像（如 RabbitMQ 目录里写死了 rabbitmqImage），同样要改写；
            // 改完仍然优先于 chart 默认值的 overlay
            Map<String, Object> explicit = base.isBlank() ? Map.of()
                    : YAML.readValue(base, new TypeReference<Map<String, Object>>() { });
            @SuppressWarnings("unchecked")
            Map<String, Object> mirroredExplicit = (Map<String, Object>) ImageRewriter
                    .rewrite(explicit, imageRegistryHost, imageRegistryProject);
            if (overlay.isEmpty() && mirroredExplicit.equals(explicit)) {
                return base;
            }
            return YAML.writeValueAsString(ChartImageOverlay.merge(overlay, mirroredExplicit));
        } catch (Exception e) {
            // 改写失败不该把 Operator 装不上：退回原始 values（镜像走上游，但功能可用）
            return base;
        }
    }

    /**
     * 综合发布、CRD 和工作负载的观测结果判断安装状态。
     *
     * @param clusterId 目标集群标识
     * @param code 在目录中定位 Operator 定义的中间件产品编码
     */
    public MiddlewareOperatorStatusDTO status(String clusterId, String code) {
        MiddlewareOperatorCatalog.Entry entry = catalog.require(code);
        KubernetesClient client = clients.getAdminClient(clusterId);

        // 所需 CRD 必须全部存在，已进入删除流程的定义不计为可用。
        boolean crds = entry.requiredCrds().stream().allMatch(n -> {
            CustomResourceDefinition crd = crdOrNull(client, n);
            return crd != null && (crd.getMetadata() == null || crd.getMetadata().getDeletionTimestamp() == null);
        });

        // 读取平台约定的 Helm 发布清单，后续按清单识别要核对的工作负载。
        HelmResult manifest = helm.manifest(clients.adminKubeconfig(clusterId),
                MiddlewareOperatorCatalog.releaseName(code), MiddlewareOperatorCatalog.NAMESPACE);
        boolean releaseExists = manifest.ok();
        // 发布存在只说明 Helm 返回成功。需要完整识别所有必要工作负载，才能据此判断状态和版本。
        WorkloadManifest parsed = workloadsOf(releaseExists ? manifest.output() : null);
        List<Workload> workloads = parsed.workloads();
        // 安装验收继续要求副本齐备。业务入口允许部分副本就绪，但不能略过任何必要工作负载。
        List<String> partial = new ArrayList<>();
        // CRD 不全或清单没有工作负载时不探测副本。首个不可用的工作负载即阻止创建。
        boolean available = crds && parsed.complete() && !workloads.isEmpty()
                && workloadsAvailable(client, workloads, partial);
        boolean ready = available && partial.isEmpty();

        MiddlewareOperatorStatusDTO out = new MiddlewareOperatorStatusDTO();
        out.setCode(code);
        // helm get manifest 还可能因超时、权限或网络失败，只有明确的 not found 才能用于残留提示。
        ReleaseState state = releaseExists ? ReleaseState.PRESENT
                : manifest.output() != null && manifest.output().contains("release: not found")
                ? ReleaseState.MISSING : ReleaseState.UNKNOWN;
        out.setOperatorResources(new MiddlewareOperatorResources(MiddlewareOperatorCatalog.NAMESPACE,
                MiddlewareOperatorCatalog.releaseName(code), entry.requiredCrds(), state));
        out.setChartVersion(entry.chartVersion());
        // 「已安装」只认本平台自己的 helm release：CRD 可能是别人早先装的（真集群上 ECK 就是），
        // 把 CRD 存在算作已安装会让卡片状态与事实相反
        out.setInstalled(releaseExists);
        out.setReady(ready);
        out.setAvailable(available);
        // 「有没有升级可做」以集群里实际的 chart 版本为准：Deployment/StatefulSet 上有 helm.sh/chart 标签
        String installedVersion = releaseExists && parsed.complete() ? installedChartVersion(client, workloads) : null;
        out.setInstalledChartVersion(installedVersion);
        out.setUpgradeAvailable(installedVersion != null
                && !installedVersion.equals(entry.chartVersion()));
        out.setMessage(ready ? "运行中"
                : available ? "Operator " + String.join("、", partial) + "，仍可创建实例。"
                : state == ReleaseState.UNKNOWN ? "无法确认 Helm 发布状态，请检查集群连接和权限后刷新"
                : !releaseExists ? "Operator 尚未安装（helm release 不存在）"
                : !parsed.complete() ? "Operator 发布清单不完整，无法确认工作负载，请检查发布清单后刷新"
                : !crds ? "CRD 未就绪（安装可能仍在进行）"
                : workloads.isEmpty() ? "release 清单里没有 Deployment/StatefulSet"
                : "Operator 工作负载未就绪");
        return out;
    }

    /** 按清单顺序检查必要的工作负载，并保留副本尚在调整中的提示。 */
    private boolean workloadsAvailable(KubernetesClient client, List<Workload> workloads, List<String> partial) {
        for (Workload w : workloads) {
            WorkloadStatus status = workloadStatus(client, w.kind(), w.name());
            if (!status.available()) {
                return false;
            }
            if (!status.complete()) {
                String state = status.ready() < status.desired() ? "部分就绪" : "副本调整中";
                partial.add(state + "（" + status.ready() + "/" + status.desired() + "）");
            }
        }
        return true;
    }

    /**
     * 预检目录中要求的 CRD。已有对象明确标注其他 Helm 发布名时拒绝接管。
     * <p>缺少发布名时，仅对不通过 {@code crds/} 分发的定义要求 Helm 管理标签。
     */
    void assertCrdsNotForeign(String clusterId, MiddlewareOperatorCatalog.Entry entry) {
        // 用目录生成的发布名比对现有 CRD 的 Helm 归属注解。
        String release = MiddlewareOperatorCatalog.releaseName(entry.code());
        KubernetesClient client = clients.getAdminClient(clusterId);
        for (String name : entry.requiredCrds()) {
            CustomResourceDefinition crd = crdOrNull(client, name);
            if (crd == null || crd.getMetadata() == null) {
                continue;
            }
            Map<String, String> labels = crd.getMetadata().getLabels() == null ? Map.<String, String>of()
                    : crd.getMetadata().getLabels();
            Map<String, String> anns = crd.getMetadata().getAnnotations() == null ? Map.<String, String>of()
                    : crd.getMetadata().getAnnotations();
            String owner = anns.get("meta.helm.sh/release-name");
            if (owner != null && !owner.equals(release)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "CRD " + name + " 已由另一个 Helm release（" + owner + "）管理，拒绝接管");
            }
            if (owner == null && !entry.crdsShipInCrdsDir()
                    && !"Helm".equals(labels.get("app.kubernetes.io/managed-by"))) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "CRD " + name + " 已存在但不由 Helm 管理，拒绝接管（请先手工清理或改由平台安装）");
            }
        }
    }

    /**
     * 从工作负载的 {@code helm.sh/chart} 标签（格式 {@code <chart 名>-<版本>}）里取实际安装的版本。
     * 读不到返回 null —— 卡片就按「已安装、版本未知」展示，不误报可升级。
     */
    String installedChartVersion(KubernetesClient client, List<Workload> workloads) {
        if (client == null) {
            return null;
        }
        for (Workload w : workloads) {
            Map<String, String> labels = null;
            if ("StatefulSet".equals(w.kind())) {
                StatefulSet sts = client.apps().statefulSets()
                        .inNamespace(MiddlewareOperatorCatalog.NAMESPACE).withName(w.name()).get();
                labels = sts == null || sts.getMetadata() == null ? null : sts.getMetadata().getLabels();
            } else {
                Deployment d = client.apps().deployments()
                        .inNamespace(MiddlewareOperatorCatalog.NAMESPACE).withName(w.name()).get();
                labels = d == null || d.getMetadata() == null ? null : d.getMetadata().getLabels();
            }
            String chart = labels == null ? null : labels.get("helm.sh/chart");
            String version = versionOf(chart);
            if (version != null) {
                return version;
            }
        }
        return null;
    }

    /** {@code eck-operator-3.5.0} → {@code 3.5.0}（取末尾的 semver） */
    static String versionOf(String helmChartLabel) {
        if (helmChartLabel == null) {
            return null;
        }
        Matcher m = Pattern.compile("(\\d+\\.\\d+\\.\\d+)$").matcher(helmChartLabel.trim());
        return m.find() ? m.group(1) : null;
    }

    /** 读一个 CRD（包级：单测覆写它来跳过 fabric8 客户端链）。 */
    CustomResourceDefinition crdOrNull(
            KubernetesClient client, String name) {
        return client.apiextensions().v1().customResourceDefinitions().withName(name).get();
    }

    /** 同一次读取同时判断安装完成和业务可用，不重复查询工作负载。 */
    WorkloadStatus workloadStatus(KubernetesClient client, String kind, String name) {
        if ("StatefulSet".equals(kind)) {
            return WorkloadStatus.of(client.apps().statefulSets()
                    .inNamespace(MiddlewareOperatorCatalog.NAMESPACE).withName(name).get());
        }
        return WorkloadStatus.of(client.apps().deployments()
                .inNamespace(MiddlewareOperatorCatalog.NAMESPACE).withName(name).get());
    }

    /**
     * 就绪与期望副本数及工作负载是否有状态。
     *
     * @param ready 就绪副本数
     * @param desired 期望副本数
     * @param stateful 是否为有状态工作负载
     */
    record WorkloadStatus(Integer ready, Integer desired, boolean stateful) {
        static final WorkloadStatus UNKNOWN = new WorkloadStatus(null, null, false);

        static WorkloadStatus of(Deployment d) {
            if (d == null || d.getSpec() == null || d.getStatus() == null ||
                    (d.getMetadata() != null && d.getMetadata().getDeletionTimestamp() != null)) {
                return UNKNOWN;
            }
            return new WorkloadStatus(d.getStatus().getReadyReplicas(), d.getSpec().getReplicas(), false);
        }

        static WorkloadStatus of(StatefulSet s) {
            if (s == null || s.getSpec() == null || s.getStatus() == null ||
                    (s.getMetadata() != null && s.getMetadata().getDeletionTimestamp() != null)) {
                return UNKNOWN;
            }
            return new WorkloadStatus(s.getStatus().getReadyReplicas(), s.getSpec().getReplicas(), true);
        }

        boolean available() {
            return ReplicaAvailability.serving(ready, desired);
        }

        boolean complete() {
            return available() && (stateful ? ready >= desired : ready.equals(desired));
        }
    }

    /**
     * 记录从 Helm 发布清单中识别的工作负载和文档完整性。
     *
     * @param workloads 按原顺序解析出的 Deployment 和 StatefulSet
     * @param complete 所有非空文档均能解析并识别类型，且工作负载名称有效
     */
    record WorkloadManifest(List<Workload> workloads, boolean complete) {
    }

    /** 逐段识别工作负载，保留有效项供核对。任何损坏的文档都不能直接从验收范围中消失。 */
    WorkloadManifest workloadsOf(String manifest) {
        if (manifest == null || manifest.isBlank()) {
            return new WorkloadManifest(List.of(), true);
        }
        List<Workload> workloads = new ArrayList<>();
        boolean complete = true;
        for (String doc : manifest.split("(?m)^---(?:[ \\t]+#.*)?[ \\t]*$")) {
            // 允许 Helm 插入的空段和纯注释，不能将带来源注释的分隔符并入前一个对象。
            if (doc.lines().allMatch(line -> line.isBlank() || line.stripLeading().startsWith("#"))) {
                continue;
            }
            if (!readWorkload(doc, workloads)) {
                complete = false;
            }
        }
        return new WorkloadManifest(workloads, complete);
    }

    /** 已知其他类型的资源直接跳过。解析器的错误消息可能包含 Secret 内容，只记录异常类型。 */
    private static boolean readWorkload(String doc, List<Workload> workloads) {
        Map<?, ?> resource;
        try {
            resource = YAML.readValue(doc, Map.class);
        } catch (RuntimeException failure) {
            log.warn("Operator 发布清单解析失败，异常类型 {}", failure.getClass().getSimpleName());
            return false;
        }
        if (resource == null || !(resource.get("kind") instanceof String kind) || kind.isBlank()) {
            log.warn("Operator 发布清单缺少有效的资源类型");
            return false;
        }
        if (!"Deployment".equals(kind) && !"StatefulSet".equals(kind)) {
            return true;
        }
        if (!(resource.get("metadata") instanceof Map<?, ?> metadata)
                || !(metadata.get("name") instanceof String name) || name.isBlank()) {
            log.warn("Operator 发布清单的 {} 缺少有效名称", kind);
            return false;
        }
        workloads.add(new Workload(kind, name));
        return true;
    }

    private static String tail(String output) {
        if (output == null) {
            return "";
        }
        String s = output.strip();
        return s.length() <= 800 ? s : s.substring(s.length() - 800);
    }

    /**
     * release 清单里的一个工作负载。
     *
     * @param kind 工作负载类型
     * @param name 工作负载名称
     */
    record Workload(String kind, String name) {
    }
}
