package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import static com.coding.common.models.k8s.ReplicaAvailability.partialWarning;
import static com.coding.common.models.k8s.ReplicaAvailability.serving;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.image.ImageMirroring;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.WorkloadProbeResultDTO;
import com.coding.common.models.k8s.dto.WorkloadProbeTargetDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.install.InstallHistory;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.components.ClusterComponentCatalog;
import com.coding.platformapi.components.ComponentDef;
import com.coding.platformapi.components.ComponentProbe;
import com.coding.platformapi.components.ComponentWorkloads;
import com.coding.platformapi.components.HboneWindows;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.MonitoringStorage;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.OtelRecipe;
import com.coding.platformapi.components.OtelObjects;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.components.install.IstioInstallHandler;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerUnauthorizedException;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.images.ImageSource;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.models.ComponentReleaseDTO;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.EditableFieldDTO;
import com.coding.platformapi.models.EsConfig;
import com.coding.platformapi.models.HarborInstallRequest;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.SecretRef;
import com.coding.platformapi.models.SeaweedInstallRequest;
import com.coding.platformapi.models.TempoStorageConfig;
import com.coding.platformapi.models.ThanosInstallRequest;
import com.coding.platformapi.registry.HarborInstallLocator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.ObjectFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import java.util.stream.Collectors;

/**
 * 集群组件状态的<b>唯一派生实现</b>：目录（判什么）+ capability 列（API group 那一半）+
 * 一次活探测（工作负载那一半）→ 四态 → 两个投影。
 *
 * <h2>四态的意义</h2>
 * {@code UNKNOWN}（探测失败 / 未探测）与 {@code NOT_INSTALLED}（探测成功但没命中）必须分开 ——
 * 把"不知道"说成"没装"是本仓修过一次的坑（见 {@code MeshStatusDTO} 的注释）。
 *
 * <h2>为什么必须缓存</h2>
 * 门控收口后，<b>每个租户进 CI 页 / 网格页都会触发一次</b>。不挡的话一个 20 人的团队进进出出
 * 就是几百次集群调用。45s 是"多新算够新"的取舍：组件是分钟级变化的东西。
 * <b>缓存不随租户变</b> —— 探测结果里没有任何按租户切分的内容。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ClusterComponentService {
    @Value("${platform.alert.webhook.gateway-urls:}")
    private String alertGatewayUrls;

    public static final String HEALTHY = "INSTALLED_HEALTHY";
    public static final String UNHEALTHY = "INSTALLED_UNHEALTHY";
    public static final String NOT_INSTALLED = "NOT_INSTALLED";
    public static final String UNKNOWN = "UNKNOWN";
    private static final String INCOMPLETE_PROBE = "探测结果不完整（适配器少回了一条）";

    // v5 将连接版本和采样顺序纳入校验，不读取旧实例写入的无版本列表。
    private static final String KEY_PREFIX = "cluster:components:v5:";
    /** 45s —— 组件是分钟级变化的东西；装完想看最新状态走「重新探测」（探完覆写缓存） */
    private static final Duration TTL = Duration.ofSeconds(45);
    private static final TypeReference<StatusSnapshot> STATUS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> SNAPSHOT_TYPE = new TypeReference<>() {};
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ClusterComponentCatalog catalog;
    private final ClusterCapabilityService capabilityService;
    private final K8sComponentClient client;
    private final RedisJsonCache cache;
    /** 可安装版本来自 recipe（按集群画像取哪一套） */
    private final ClusterService clusterService;
    private final ComponentRecipeCatalog recipes;
    /** 编辑表单要显示"当前生效"的地址：从上次成功操作的快照里读 */
    private final PlatformComponentOperationMapper operationMapper;
    // 镜像源解析需要反查托管 Harbor 的本地状态。只在业务集群需要解析来源时取服务。
    private final ObjectFactory<ImageRegistryService> imageRegistry;

    /** full 投影：状态 + 版本 + 命名空间 + detail + 功能映射（管理员） */
    public List<ComponentStatusDTO> status(String clusterId) {
        return sample(clusterId, false).statuses();
    }

    /** 仅管理员组件页需要的实时配置和归属信息，不能改动共享探测缓存。 */
    public List<ComponentStatusDTO> adminStatus(String clusterId) {
        ArrayList<ComponentStatusDTO> rows = new ArrayList<ComponentStatusDTO>();
        for (ComponentStatusDTO cached : status(clusterId)) {
            ComponentStatusDTO row = new ComponentStatusDTO();
            BeanUtils.copyProperties(cached, row);
            rows.add(row);
            if ("calico".equals(row.getCode()) && (HEALTHY.equals(row.getState()) || UNHEALTHY.equals(row.getState()))) {
                // 只为已探测到 Calico 的管理视图补充主机端点状态。
                row.setCalicoHostEndpoint(readCalicoHostEndpoint(clusterId));
                continue;
            }
            if (!GpuOperatorPolicy.CODE.equals(row.getCode())) {
                continue;
            }
            try {
                // 将实时 GPU 预检结果投影到管理视图副本，避免修改共享组件状态。
                GpuComponent.project(row, client.gpuPreflight(clusterId));
                if (canServe(row)) {
                    row.setFeatureWarning(partialWarning("GPU Operator 控制器", row.getReady(), row.getDesired(), false));
                }
            } catch (RuntimeException unavailable) {
                log.warn("GPU 预检不可用，集群 {}，异常类型={}", clusterId, unavailable.getClass().getSimpleName());
                // 预检失败时按缺少预检结果处理，仍保留其他组件的状态。
                GpuComponent.project(row, null);
            }
        }
        diagnoseWorkloads(clusterId, rows);
        return rows;
    }

    /** 实时健康只补充管理端。安装状态、版本、操作结果和租户功能开关各有自己的数据源。 */
    private void diagnoseWorkloads(String clusterId, List<ComponentStatusDTO> rows) {
        List<ComponentWorkloads.Probe> probes = rows.stream().filter(row -> HEALTHY.equals(row.getState()) || UNHEALTHY.equals(row.getState()))
                .flatMap(row -> ComponentWorkloads.forComponent(row).stream()).toList();
        if (probes.isEmpty()) {
            return;
        }
        List<ComponentHealth> results;
        try {
            results = client.diagnoseComponents(clusterId, probes.stream().map(ComponentWorkloads.Probe::target).toList());
        } catch (RuntimeException unavailable) {
            log.warn("集群 {} 的组件副本诊断暂不可用，保留原探测结果，异常类型={}", clusterId, unavailable.getClass().getSimpleName());
            results = List.of();
        }
        Map<String, List<ComponentHealth.Workload>> byCode = new LinkedHashMap<>();
        for (int i = 0; i < probes.size(); i++) {
            ComponentWorkloads.Probe probe = probes.get(i);
            ComponentHealth.Target target = probe.target();
            List<ComponentHealth.Workload> workloads =
                    byCode.computeIfAbsent(target.code(), ignored -> new ArrayList<>());
            ComponentHealth result = results != null && results.size() == probes.size() ? results.get(i) : null;
            if (result == null || !target.code().equals(result.code()) || result.workloads() == null) {
                List<ComponentHealth.Issue> issues = result != null && target.code().equals(result.code())
                        && result.issues() != null && !result.issues().isEmpty() ? result.issues()
                        : List.of(new ComponentHealth.Issue("UNKNOWN", "暂时无法读取工作负载，请重新探测。"));
                workloads.add(new ComponentHealth.Workload(target.name(), target.namespace(), target.kind(), null, null, issues));
            } else if (result.workloads().isEmpty() && probe.required()) {
                workloads.add(new ComponentHealth.Workload(target.name(), target.namespace(), target.kind(), null, null,
                        List.of(new ComponentHealth.Issue("WORKLOAD", "未找到预期的工作负载，请检查组件部署。"))));
            } else {
                workloads.addAll(result.workloads());
            }
        }
        for (ComponentStatusDTO row : rows) {
            List<ComponentHealth.Workload> workloads = byCode.get(row.getCode());
            if (workloads == null) {
                continue;
            }
            row.setCoreServices(workloads.stream().filter(w -> !"daemonset".equals(w.kind())).toList());
            row.setNodeCoverage(workloads.stream().filter(w -> "daemonset".equals(w.kind())).toList());
            if (row.getHealthIssues() == null && UNHEALTHY.equals(row.getState())) {
                row.setHealthIssues(workloads.stream().filter(w -> row.getWorkloadName().equals(w.name()))
                        .flatMap(w -> w.issues().stream()).toList());
            }
        }
    }

    private CalicoHostEndpointStatusDTO readCalicoHostEndpoint(String clusterId) {
        try {
            CalicoHostEndpointStatusDTO live = client.calicoHostEndpoint(clusterId);
            if (live != null) {
                return live;
            }
        } catch (RuntimeException unavailable) {
            log.warn("无法读取 Calico HostEndpoint，集群 {}，异常类型={}", clusterId, unavailable.getClass().getSimpleName());
        }
        return new CalicoHostEndpointStatusDTO(null, false, "无法读取 HostEndpoint 当前配置，请重新探测后再修改", null);
    }

    /**
     * flags 投影：功能 code → 能不能用 + 一句话原因，**不含版本/命名空间/detail**。
     * <p>每个必需服务都要可用。部分就绪或节点覆盖不足时单独返回 warning。
     */
    public Map<String, ComponentFlagDTO> flags(String clusterId) {
        List<ComponentStatusDTO> all;
        try {
            all = status(clusterId);
        } catch (RuntimeException e) {
            log.warn("无法读取集群 {} 组件状态，依赖组件的功能按未知处理，异常类型={}", clusterId, e.getClass().getSimpleName());
            all = List.of();
        }
        Map<String, ComponentFlagDTO> out = new LinkedHashMap<>();
        for (String feature : catalog.featureCodes()) {
            if ("gpu-operator-management".equals(feature)) {
                continue; // administrator-only lifecycle
            }
            if (ComponentFeatureGuard.REGISTRY.equals(feature) && !all.isEmpty()
                    && all.stream().noneMatch(row -> "harbor".equals(row.getCode()))
                    && "BUSINESS".equals(profileOf(clusterId))) {
                out.put(feature, registrySourceFlag(clusterId));
            } else {
                out.put(feature, localFlag(all, feature));
            }
        }
        ComponentFlagDTO collection = out.get(ComponentFeatureGuard.OTEL_COLLECTION);
        if (collection != null) {
            out.put("otel-logs", collection.available() ? otelLogsFlag(clusterId, collection) : collection);
        }
        return out;
    }

    /** 受管地址必须检查实际部署地。此处不再解析镜像来源，避免反复回退。 */
    public ComponentFlagDTO localRegistryFlag(String clusterId) {
        // 只看该集群自身的镜像仓库能力，避免再次解析跨集群镜像来源。
        return localFlag(status(clusterId), ComponentFeatureGuard.REGISTRY);
    }

    private ComponentFlagDTO registrySourceFlag(String clusterId) {
        HarborInstallLocator.Gate gate = imageRegistry.getObject().platformGate(clusterId);
        if (gate.issue() == null) {
            return new ComponentFlagDTO(true, null, List.of(), gate.warning());
        }
        return new ComponentFlagDTO(false, gate.issue(), List.of("平台镜像仓库"));
    }

    private ComponentFlagDTO localFlag(List<ComponentStatusDTO> all, String feature) {
        List<String> missing = new ArrayList<>();
        List<String> reasons = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (ComponentDef dep : catalog.componentsOf(feature)) {
            ComponentStatusDTO row = all.stream().filter(s -> dep.code().equals(s.getCode())).findFirst().orElse(null);
            String reason = reasonOf(row, dep.name(), feature);
            if (reason != null) {
                missing.add(dep.name());
                reasons.add(reason);
            } else {
                if (row.getFeatureWarning() != null) {
                    warnings.add(row.getFeatureWarning());
                }
                Map<String, String> scoped = row.getFeatureWarnings();
                if (scoped != null && scoped.containsKey(feature)) {
                    warnings.add(scoped.get(feature));
                }
            }
        }
        // 只有依赖全部可用时才返回合并后的警告，否则仅列出缺失依赖及原因。
        return new ComponentFlagDTO(missing.isEmpty(),
                reasons.isEmpty() ? null : String.join("；", reasons), missing,
                missing.isEmpty() ? ComponentFeatureGuard.mergeWarnings(warnings.toArray(String[]::new)) : null);
    }

    /**
     * 工作负载日志开关的可用性：采集栈可用且上次成功安装时开了「应用日志」。
     *
     * <p>只装了 operator、没开应用日志时，gateway 没有 logs 管道 —— 工作负载这边的
     * 应用日志/文件日志上报都会被 gateway 丢弃，ES 里什么都不会有。这个旗标让工作负载页
     * 直接把日志开关禁掉并说明原因，而不是让用户配完才发现没数据。
     *
     * <p>与其它 feature 旗标不同，它读的是**配置**（上次成功操作的快照），不是安装状态。
     */
    private ComponentFlagDTO otelLogsFlag(String clusterId, ComponentFlagDTO collection) {
        PlatformComponentOperation last;
        try {
            // 卸载成功后，即使历史快照保留了日志开关也不能向应用开放。
            last = InstallHistory.installation(operationMapper.selectLatestSuccess(clusterId, "otel-operator"));
        } catch (RuntimeException e) {
            log.warn("无法读取集群 {} 的 OTel 日志设置，异常类型={}", clusterId, e.getClass().getSimpleName());
            return new ComponentFlagDTO(false, "暂时无法获取 OTel 日志设置，请重新探测", List.of());
        }
        boolean logs = last != null && Boolean.TRUE.equals(logsEnabledOf(last.getValuesSnapshot()));
        return logs
                ? collection
                : new ComponentFlagDTO(false,
                        "OTel 采集栈未开启「应用日志」（gateway 没有 logs 管道），请先在集群组件页打开",
                        List.of());
    }

    /** {@code __platform.otel.logsEnabled}；快照缺失/旧格式返回 null */
    private static Boolean logsEnabledOf(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return null;
        }
        try {
            Map<String, Object> snapshot = JSON.readValue(snapshotJson, SNAPSHOT_TYPE);
            if (!(snapshot.get("__platform") instanceof Map<?, ?> platform)
                    || !(platform.get("otel") instanceof Map<?, ?> otel)) {
                return null;
            }
            return otel.get("logsEnabled") instanceof Boolean b ? b : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 主动探测绕过缓存，返回真正写入版本历史的字段名。 */
    public List<String> refresh(String clusterId) {
        return sample(clusterId, true).saved();
    }

    /**
     * 同一个连接版本的共享缓存内容。
     *
     * @param sampledAt 采样顺序，和持久化的版本时间使用同一值
     * @param statuses 集群组件状态，不包含管理页面的实时配置
     */
    record StatusSnapshot(long sampledAt, List<ComponentStatusDTO> statuses) {}

    /**
     * 两种探测入口共享的结果。
     *
     * @param statuses 本次读取或实际探测的组件状态
     * @param saved 主动刷新时已保存的版本字段，普通查询为空
     */
    private record ProbeResult(List<ComponentStatusDTO> statuses, List<String> saved) {}

    /** 主动刷新和缓存未命中共用采样顺序，普通查询不写版本历史。 */
    private ProbeResult sample(String clusterId, boolean refresh) {
        ClusterService.ProbeState before = clusterService.probeState(clusterId);
        if (before == null) {
            return new ProbeResult(probe(clusterId), List.of());
        }
        // 相同集群的采样标记和结果落在同一个 Redis 槽，连接变更后直接隔离旧缓存。
        String key = KEY_PREFIX + "{" + clusterId + "}:" + before.revision();
        if (!refresh) {
            StatusSnapshot cached = cache.getMany(List.of(key), STATUS_TYPE).get(key);
            if (cached != null && cached.sampledAt() >= before.latestSample() && cached.statuses() != null) {
                return new ProbeResult(cached.statuses(), List.of());
            }
        }

        // 在发出集群请求前登记。Redis 不可用时仍探测和保存版本，但不能无条件回填缓存。
        long earliest = Math.max(System.currentTimeMillis(), before.latestSample() + 1);
        long stamp = cache.beginSample(key, earliest, TTL);
        long sampledAt = stamp > 0 ? stamp : earliest;
        List<ComponentStatusDTO> statuses = probe(clusterId);
        List<String> saved = refresh
                ? clusterService.saveProbedVersions(clusterId, before.revision(), sampledAt, statuses) : List.of();
        if (stamp > 0) {
            // 先确认数据库没有更新的观察结果，再由 Redis 原子拒绝晚到的旧采样。
            publishCurrent(clusterId, key, before.revision(), new StatusSnapshot(stamp, statuses));
        }
        return new ProbeResult(statuses, saved);
    }

    private void publishCurrent(String clusterId, String key, long revision, StatusSnapshot sample) {
        ClusterService.ProbeState current = clusterService.probeState(clusterId);
        if (current != null && current.revision() == revision && current.latestSample() <= sample.sampledAt()) {
            cache.publishSample(key, sample.sampledAt(), sample, TTL);
        }
    }

    // ---------- 派生 ----------

    // 同一次批量探测内按功能检查依赖；不参与组件本身的“任一探针命中”安装判定。
    /**
     * 关联组件功能与该功能依赖的探测目标。
     *
     * @param feature 待探测的功能
     * @param label 功能显示名称
     * @param target 探测目标
     */
    record FeatureProbe(String feature, String label, ComponentProbe target) {}
    public static final String HARBOR_ROUTE = "harbor-route";
    // 外部部署可以没有 Tigera Operator。它的就绪状态只影响降级提示，不能作为安装判据。
    static final ComponentProbe TIGERA_OPERATOR =
            new ComponentProbe("tigera-operator", "deployment", null, "tigera-operator");
    static final List<FeatureProbe> FEATURE_PROBES = List.of(
            new FeatureProbe(HARBOR_ROUTE, "Istio external-gateway",
                    new ComponentProbe("istio-system", "deployment", null, "external-gateway")),
            new FeatureProbe(ComponentFeatureGuard.AMBIENT_MESH, "Istio ztunnel",
                    new ComponentProbe("istio-system", "daemonset", null, "ztunnel")),
            new FeatureProbe(ComponentFeatureGuard.AMBIENT_MESH, "Istio CNI",
                    new ComponentProbe("istio-system", "daemonset", null, "istio-cni-node")),
            new FeatureProbe(ComponentFeatureGuard.OTEL_COLLECTION, "OpenTelemetry Collector",
                    new ComponentProbe(OtelObjects.NAMESPACE, "deployment", null, OtelObjects.GATEWAY_SERVICE)),
            new FeatureProbe(ComponentFeatureGuard.OBJECT_STORAGE, "SeaweedFS Volume",
                    new ComponentProbe("platform-storage", "statefulset", null, "seaweedfs-volume")),
            new FeatureProbe(ComponentFeatureGuard.OBJECT_STORAGE, "SeaweedFS Filer",
                    new ComponentProbe("platform-storage", "statefulset", null, "seaweedfs-filer")),
            new FeatureProbe(ComponentFeatureGuard.OBJECT_STORAGE, "SeaweedFS S3 网关",
                    new ComponentProbe("platform-storage", "deployment", null, "seaweedfs-s3")),
            new FeatureProbe(ComponentFeatureGuard.REGISTRY, "Harbor Registry",
                    new ComponentProbe("harbor", "deployment", "goharbor/registry-photon", "harbor-registry")));

    // 这些节点插件影响覆盖面，不能单凭其缺失阻断整个集群的管理或查询功能。
    static final List<FeatureProbe> COVERAGE_PROBES = List.of(
            new FeatureProbe("metrics-charts", "Prometheus 节点采集器",
                    new ComponentProbe("monitor", "daemonset", "prometheus/node-exporter", "platform-kps-prometheus-node-exporter")),
            new FeatureProbe("volume-snapshot", "NFS CSI 节点插件",
                    new ComponentProbe("kube-system", "daemonset", "sig-storage/nfsplugin", "csi-nfs-node")),
            new FeatureProbe("longhorn-storage", "Longhorn CSI 节点插件",
                    new ComponentProbe("longhorn-system", "daemonset", null, "longhorn-csi-plugin")));

    private static String probeProblem(FeatureProbe probe, WorkloadProbeResultDTO result) {
        if (result == null || result.getError() != null) {
            return "暂时无法获取 " + probe.label() + " 状态，请重新探测";
        }
        if (!result.isFound()) {
            return "当前集群缺少 " + probe.label() + "，请检查组件安装";
        }
        if (result.getDesired() == null || result.getReady() == null) {
            return "暂时无法获取 " + probe.label() + " 就绪数，请重新探测";
        }
        if (!serving(result.getReady(), result.getDesired())) {
            return probe.label() + " 未就绪，请检查组件状态";
        }
        return null;
    }

    private static String calicoWarning(String namespace, WorkloadProbeResultDTO nodes, WorkloadProbeResultDTO operator) {
        List<String> issues = new ArrayList<>();
        appendReadiness(issues, "节点代理", nodes, true);
        if ("calico-system".equals(namespace)) {
            appendReadiness(issues, "Tigera Operator", operator, false);
        }
        if (issues.isEmpty()) {
            return null;
        }
        return "Calico " + String.join("，", issues) + "。仍可操作，配置可能延迟生效，请检查组件状态。";
    }

    private static void appendReadiness(List<String> issues, String label, WorkloadProbeResultDTO probe,
                                        boolean required) {
        if (probe == null || probe.getError() != null) {
            issues.add(label + "状态未知");
        } else if (!probe.isFound()) {
            if (required) {
                issues.add("未探测到" + label);
            }
        } else if (probe.getDesired() == null || probe.getReady() == null) {
            issues.add(label + "就绪数未知");
        } else if (probe.getDesired() <= 0 || probe.getReady() < probe.getDesired()) {
            issues.add(label + "未完全就绪（" + probe.getReady() + "/" + probe.getDesired() + "）");
        }
    }

    /** 组件变更时绕过状态缓存直接读取工作负载，不更新共享缓存或执行安装操作。 */
    List<ComponentStatusDTO> probeDependencies(String clusterId) {
        return probe(clusterId);
    }

    /**
     * 按集群画像生成组件状态和各项功能的阻断、降级提示。
     *
     * @param clusterId 目标集群标识
     * @return 按目录顺序排列、适用于当前画像的组件状态
     * @throws K8sServerUnauthorizedException 本次工作负载探测未通过身份认证
     */
    private List<ComponentStatusDTO> probe(String clusterId) {
        // 能力快照用于判断 API 组和版本，工作负载的实际状态由本次探测决定。
        Map<String, List<String>> groups = capabilityService.groups(clusterId);
        // 画像不可读时保留全部组件，配方版本留空。
        String profile = profileOf(clusterId);

        ProbeResults results = new ProbeResults();
        // 每个候选在加入批次时就绑定自己的处理规则，同命名空间、同类型的目标也分别保留。
        List<ProbeTask> plan = buildProbePlan(results);
        // 所有目标只发一次请求。执行面按请求顺序逐项返回，空项也要消费，避免后续结果错配。
        Iterator<WorkloadProbeResultDTO> replies = probeWorkloads(clusterId, plan).iterator();
        for (ProbeTask task : plan) {
            // 短响应的剩余目标仍按各自规则处理，不能把缺项统一当成未安装。
            WorkloadProbeResultDTO reply = replies.hasNext() ? replies.next() : null;
            task.onResult().accept(reply);
        }

        // 先合成安装状态，再过滤画像专属组件，避免业务集群因没有本地 Harbor 被误报。
        List<ComponentStatusDTO> statuses = catalog.all().stream()
                .map(def -> compose(def, results.byCode, groups, profile))
                .filter(row -> profile == null || profile.isBlank()
                        || !recipes.supports(row.getCode())
                        || recipes.supportsProfile(row.getCode(), profile))
                .toList();
        for (ComponentStatusDTO row : statuses) {
            // 只给当前画像可见的组件附加功能限制和告警，保留组件本身的就绪状态。
            applyFeatureState(row, groups, results);
        }
        // 从成功记录恢复生效参数，最近一次尝试只参与表单预填。
        applyEffectivePlatformInputs(statuses, clusterId, profile);
        return statuses;
    }

    /**
     * 同一条任务同时用于生成请求和接收对应结果，只有目标会发往执行面。
     *
     * @param target 本次探测的工作负载或 CRD
     * @param onResult 接收该目标的结果，响应缺项时传入 null
     */
    private record ProbeTask(WorkloadProbeTargetDTO target, Consumer<WorkloadProbeResultDTO> onResult) {}

    /** 按组件主体、功能依赖、可选 Operator、节点覆盖的顺序组装一次探测。 */
    private List<ProbeTask> buildProbePlan(ProbeResults results) {
        List<ProbeTask> plan = new ArrayList<>();
        for (ComponentDef def : catalog.all()) {
            for (ComponentProbe candidate : def.probes()) {
                // 使用目录中的组件编码归并候选，不能用实际命中的工作负载名反查组件。
                WorkloadProbeTargetDTO target = targetOf(candidate);
                plan.add(new ProbeTask(target, reply -> results.collectComponent(def.code(), target, reply)));
            }
        }
        // 必需依赖失败只阻断对应功能，不参与主体是否已安装的判断。
        for (FeatureProbe dependency : FEATURE_PROBES) {
            plan.add(new ProbeTask(targetOf(dependency.target()), reply -> results.collectFeature(dependency, reply)));
        }
        // 只在 Calico 命中 calico-system 时使用 Operator 的就绪信息。
        plan.add(new ProbeTask(targetOf(TIGERA_OPERATOR), reply -> results.operator = reply));
        // 节点插件覆盖不足只提示影响范围，不阻断集群管理或查询。
        for (FeatureProbe plugin : COVERAGE_PROBES) {
            plan.add(new ProbeTask(targetOf(plugin.target()), reply -> results.collectCoverage(plugin, reply)));
        }
        return plan;
    }

    /** 整批调用失败时为每个目标保留错误，仍允许只依赖 API 组的组件使用能力快照。 */
    private List<WorkloadProbeResultDTO> probeWorkloads(String clusterId, List<ProbeTask> plan) {
        if (plan.isEmpty()) {
            return List.of();
        }
        List<WorkloadProbeTargetDTO> targets = plan.stream().map(ProbeTask::target).toList();
        try {
            List<WorkloadProbeResultDTO> replies = client.probe(clusterId, targets);
            return replies == null ? List.of() : replies;
        } catch (K8sServerUnauthorizedException denied) {
            // 401 只反映本次请求的身份，不能把 UNKNOWN 写进全体租户共用的组件缓存。
            throw denied;
        } catch (Exception e) {
            log.warn("集群 {} 工作负载探测失败，工作负载判据按 UNKNOWN 处理，异常类型={}", clusterId, e.getClass().getSimpleName());
            return targets.stream().map(target -> errorResult(target, WorkloadProbeResultDTO.READ_FAILED)).toList();
        }
    }

    /** 单次探测的归并结果。各功能保留首个阻断原因，告警按探测顺序合并。 */
    private static final class ProbeResults {
        private final Map<String, WorkloadProbeResultDTO> byCode = new HashMap<>();
        private final Map<String, WorkloadProbeResultDTO> calicoNodes = new HashMap<>();
        private final Map<String, String> problems = new LinkedHashMap<>();
        private final Map<String, String> warnings = new LinkedHashMap<>();
        private WorkloadProbeResultDTO operator;

        /** 单个候选缺失时先记为探测失败，再沿用同一组件多候选的原有优先级。 */
        private void collectComponent(String code, WorkloadProbeTargetDTO target, WorkloadProbeResultDTO reply) {
            WorkloadProbeResultDTO result = reply == null ? incompleteResult(target) : reply;
            // 任一可信命中都可确认安装。所有位置都明确未命中，才能判为未安装。
            byCode.merge(code, result, ClusterComponentService::prefer);
            if ("calico".equals(code) && "daemonset".equals(target.getKind())) {
                calicoNodes.put(target.getNamespace(), result);
            }
            if ("longhorn-manager".equals(target.getName()) && result.isFound() && result.getError() == null) {
                // Manager 同时是主体候选，它的部分就绪提示排在 CSI 节点插件之前。
                addWarning(warnings, "longhorn-storage", "Longhorn Manager", result);
            }
        }

        /** 同一功能可能依赖多个工作负载，保留第一个不可用原因。 */
        private void collectFeature(FeatureProbe probe, WorkloadProbeResultDTO result) {
            // 依赖缺失、读取失败或没有可服务副本时阻断该功能。
            String problem = probeProblem(probe, result);
            if (problem != null) {
                problems.putIfAbsent(probe.feature(), problem);
                return;
            }
            // 仍有可服务副本时只记录部分就绪提示。
            addWarning(warnings, probe.feature(), probe.label(), result);
        }

        /** 忽略无法确认的节点覆盖情况。已知期望节点数为正且无就绪节点时单独提示。 */
        private void collectCoverage(FeatureProbe probe, WorkloadProbeResultDTO result) {
            if (result == null || !result.isFound() || result.getError() != null) {
                return;
            }
            if (Integer.valueOf(0).equals(result.getReady())
                    && result.getDesired() != null && result.getDesired() > 0) {
                warnings.merge(probe.feature(), probe.label() + " 暂无就绪节点（0/" + result.getDesired()
                        + "），请检查节点覆盖情况。", ComponentFeatureGuard::mergeWarnings);
                return;
            }
            addWarning(warnings, probe.feature(), probe.label(), result);
        }
    }

    /** 区分组件级提示和单项功能限制。同一功能存在阻断原因时，不再附加降级告警。 */
    private static void applyFeatureState(ComponentStatusDTO row, Map<String, List<String>> groups,
                                          ProbeResults results) {
        Map<String, String> blocked = new LinkedHashMap<>();
        boolean available = canServe(row);
        if (available && "calico".equals(row.getCode())) {
            // 只检查本次命中的安装位置，不能混用新旧两套 Calico 的节点副本。
            WorkloadProbeResultDTO nodes = results.calicoNodes.get(row.getNamespace());
            row.setFeatureWarning(calicoWarning(row.getNamespace(), nodes, results.operator));
            // 缺 IPAMBlock 只限制 IPAM 查询，地址池、BGP 和策略仍按各自 API 判断。
            String ipamIssue = CalicoApi.IPAM.unavailableReason(groups);
            if (ipamIssue != null) {
                blocked.put(CalicoApi.IPAM.feature, ipamIssue);
            }
        }
        if (available && !"daemonset".equals(row.getWorkloadKind())) {
            // NFS 卷供应控制器也由存储类接口直接检查，统一名称便于合并相同的提示。
            String label = "csi-driver-nfs".equals(row.getCode()) ? "NFS CSI 卷供应控制器" : row.getName();
            String primary = partialWarning(label, row.getReady(), row.getDesired(), false);
            if (primary != null) {
                // 主工作负载的副本提示排在组件专项提示之前。
                row.setFeatureWarning(ComponentFeatureGuard.mergeWarnings(primary, row.getFeatureWarning()));
            }
        }
        Map<String, String> degraded = new LinkedHashMap<>();
        List<String> features = new ArrayList<>(row.getFeatures());
        // Harbor 的 route 安装模式固定引用平台对外网关。其余路由可选其他控制器。
        if ("istio".equals(row.getCode())) {
            features.add(HARBOR_ROUTE);
        }
        for (String code : features) {
            if (results.problems.containsKey(code)) {
                blocked.put(code, results.problems.get(code));
            } else if (available && results.warnings.containsKey(code)) {
                degraded.put(code, results.warnings.get(code));
            }
        }
        row.setFeatureBlocks(blocked);
        row.setFeatureWarnings(degraded);
    }

    /**
     * 把「上次成功操作」里记的平台输入填回状态。
     *
     * <p>安装表单用平台默认值预填；**编辑表单**必须预填**当前生效**的地址 ——
     * 否则用户改完 webhook / Thanos Receive 后再打开编辑，看到的还是平台默认值，
     * 分不清到底哪个在生效。
     */
    private void applyEffectivePlatformInputs(List<ComponentStatusDTO> statuses, String clusterId, String profile) {
        Map<String, PlatformComponentOperation> latest;
        Map<String, PlatformComponentOperation> attempts;
        try {
            latest = operationMapper.selectLatestSuccesses(clusterId).stream()
                    .collect(Collectors.toMap(PlatformComponentOperation::getComponentCode,
                            o -> o, (a, b) -> a));
            // 当前安装周期的尝试只用于回填，不能当作生效版本。
            attempts = operationMapper.selectLatestAttempts(clusterId).stream()
                    .collect(Collectors.toMap(PlatformComponentOperation::getComponentCode,
                            o -> o, (a, b) -> a));
        } catch (Exception e) {
            // 读操作记录失败不影响状态探测本身；地址按未知处理（编辑表单退回平台默认值）
            log.warn("读取集群 {} 的组件操作快照失败", clusterId, FailureDiagnostics.diagnostic(e));
            return;
        }
        for (ComponentStatusDTO s : statuses) {
            PlatformComponentOperation op = InstallHistory.installation(latest.get(s.getCode()));
            if (op == null) {
                // 没有成功记录 → 使用本轮最近一次安装尝试，只做表单预填。
                // 否则装失败后表单全变默认值，用户得凭记忆重填一遍（2026-10-27 用户撞到）。
                PlatformComponentOperation attempt = InstallHistory.installation(attempts.get(s.getCode()));
                if (attempt != null) {
                    // 尝试记录只用于恢复表单，不能据此把版本或 Istio 证书标为已生效。
                    prefillFrom(s, parseSnapshot(attempt.getValuesSnapshot()), profile, false);
                }
                continue;
            }
            // 「版本 → chart」显示已装版本（这条记录的 toVersion），不是 recipe 的当前版本
            s.setInstalledChartVersion(installedChartVersionOf(recipes.recipeOf(s.getCode(), profile), op));
            // 成功快照同时用于恢复普通表单和仅在安装成功后生效的设置。
            prefillFrom(s, parseSnapshot(op.getValuesSnapshot()), profile, true);
        }
    }

    /** 把一份 values 快照里的平台输入 / 可编辑当前值填回状态（成功与失败记录共用） */
    private void prefillFrom(ComponentStatusDTO s, Map<String, Object> snapshot, String profile, boolean successful) {
        // 分离快照中的平台表单字段，发布级可编辑项仍从各自的 values 读取。
        Map<String, Object> platform = platformOf(snapshot);
        if ("longhorn".equals(s.getCode()) && snapshot.get(LonghornPlan.RELEASE) instanceof Map<?, ?> values
                && values.get("platformLonghorn") != null) {
            // Longhorn 的磁盘计划保存在主发布下，需要单独恢复。
            s.setLonghorn(JSON.convertValue(values.get("platformLonghorn"), LonghornPlan.class));
        }
        // 普通组件优先沿用显式选择；GPU 和已有 Longhorn 计划保留未记载来源时的官方镜像语义。
        boolean recorded = platform.get("imageSource") instanceof String;
        if ((recorded && s.isImageMirroring() && !"harbor".equals(s.getCode()))
                || s.getLonghorn() != null || "gpu-operator".equals(s.getCode())) {
            s.setImageSourceCurrent(ImageSource.saved(platform).name());
        }
        if (s.isPlatformAlerting() && platform.get("alertWebhookUrl") instanceof String url) {
            s.setAlertWebhookUrl(url);
        }
        if (s.isThanosRemoteWrite() && platform.get("thanosReceiveUrl") instanceof String url) {
            s.setThanosReceiveUrl(url);
        }
        if (s.isThanosInstall()) {
            // 恢复本地安装 Thanos 所需的桶、端点和凭据引用，与远程写入地址分开。
            s.setThanosInstallCurrent(thanosInstallOf(platform));
        }
        if (s.isTektonProfile() && platform.get("tektonProfile") instanceof String p) {
            s.setTektonProfileCurrent(p);
        }
        if (s.isTempoRemoteWrite() && platform.get("otel") instanceof Map<?, ?> otelMap) {
            s.setTempoEndpoint(asString(((Map<?, ?>) otelMap).get("tempoEndpoint")));
        }
        if (s.isOtelInstrumentation()) {
            // 仅在配方管理观测接入时恢复采集网关、Tempo 和日志存储配置。
            s.setOtelInstallCurrent(otelInstallOf(platform));
        }
        if (s.isSeaweedStorage()) {
            // 还原对象存储的卷容量、副本和入口，实际可用性仍由探测结果判定。
            s.setSeaweedCurrent(seaweedOf(platform));
        }
        if (successful && "istio".equals(s.getCode())) {
            // 失败记录中的域名和 Secret 尚未生效，重试必须由用户重新选择。
            s.setIstioHttpsCurrent(IstioInstallHandler.istioHttpsOf(platform));
        }
        if (s.isHarborRegistry()) {
            // 恢复 Harbor 安装时选择的暴露方式、后端连接和代理参数。
            s.setHarborCurrent(harborOf(platform));
        }
        // 按当前配方声明的可编辑项回填各发布的快照值。
        applyCurrentEditableValues(s, snapshot, profile);
    }

    /**
     * 已装 chart 版本 = 最近一次成功操作记的 {@code toVersion}；只有一处例外：
     * 那个值与**随附 release** 的 chart 版本恰好相同、又不是主 release 的版本 —— 这是历史 bug 的形状
     * （2026-10-20 前 Istio 的 toVersion 记的是第一个 release = Gateway API 的 1.6.2，用户当场指出）。
     * 这种记录按"未知"处理（页面显示「—」），不能把别的 chart 的版本号冒充成组件版本。
     *
     * <p>升级后旧版本（如 1.30.6）不在 recipe 里了，属于正常情况：只要它不等于任何一个随附 release 的
     * 版本，就照实显示 —— 否则用户看不出这个小版本跟平台内置版本的差别。
     */
    private static String installedChartVersionOf(ComponentRecipe recipe, PlatformComponentOperation op) {
        String recorded = op.getToVersion();
        if (recipe == null || recipe.releases().isEmpty() || recorded == null || recorded.isBlank()) {
            return recorded;
        }
        if (recorded.equals(ReleaseSpec.primaryChartVersion(recipe.releases()))) {
            return recorded;
        }
        boolean looksLikeAnotherChart = recipe.releases().stream()
                .filter(r -> !r.primary())
                .anyMatch(r -> recorded.equals(r.chartVersion()));
        return looksLikeAnotherChart ? null : recorded;
    }

    /**
     * 可编辑字段的"当前生效值"：上次成功的 values 快照里，组件本体 release 下按路径取。
     * 没有记录 / 路径不存在 → 不填（前端退回 recipe 默认值）。
     */
    @SuppressWarnings("unchecked")
    private void applyCurrentEditableValues(ComponentStatusDTO s, Map<String, Object> snapshot, String profile) {
        if (s.getEditableFields() == null || s.getEditableFields().isEmpty()) {
            return;
        }
        ComponentRecipe recipe = recipes.recipeOf(s.getCode(), profile);
        if (recipe == null || recipe.releases().isEmpty()) {
            return;
        }
        // ⚠️ 可编辑字段分散在多个 release 里（Istio：istiod 的副本/资源 + external-gateway 的 Service
        //    类型/端口）。**不能只读第一个 release** —— 合并 Gateway API 后排第一的是它，一个可编辑字段都没有，
        //    症状是「装好了，再点编辑全是默认值」（2026-10-20 用户实报）。
        List<Map<String, Object>> releaseValues = new ArrayList<>();
        for (ReleaseSpec r : recipe.releases()) {
            Object values = snapshot.get(r.releaseName());
            if (values instanceof Map<?, ?> map) {
                Map<String, Object> typed = (Map<String, Object>) map;
                if (!releaseValues.contains(typed)) { // 同名 release 的两遍安装只算一份
                    releaseValues.add(typed);
                }
            }
        }
        if (releaseValues.isEmpty()) {
            return;
        }
        // 同一字段在多个发布中都有值时，按安装配方的顺序取第一个非 null 值。
        for (EditableFieldDTO f : s.getEditableFields()) {
            for (Map<String, Object> values : releaseValues) {
                Object current = valueAtPath(values, f.getKey());
                if (current != null) {
                    f.setCurrentValue(MonitoringStorage.displayValue(f.getKey(), current));
                    break;
                }
            }
        }
    }

    /** 按点分路径从 values 树里取值（与安装侧 putPath 同一约定）；不存在 → null */
    private static Object valueAtPath(Map<String, Object> root, String path) {
        Object cursor = root;
        for (String part : path.split("\\.")) {
            if (!(cursor instanceof Map<?, ?> map)) {
                return null;
            }
            cursor = map.get(part);
            if (cursor == null) {
                return null;
            }
        }
        return cursor;
    }

    /** {@code values_snapshot} 整棵；解析失败按空处理（不猜） */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseSnapshot(String snapshotJson) {
        if (snapshotJson == null || snapshotJson.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(snapshotJson, SNAPSHOT_TYPE);
        } catch (Exception e) {
            return Map.of();
        }
    }

    /** {@code values_snapshot.__platform}；没有按空处理 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> platformOf(Map<String, Object> snapshot) {
        Object platform = snapshot.get("__platform");
        return platform instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    /** {@code __platform.thanosInstall} → 编辑表单的当前值；没有记录返回 null（表单退回空值） */
    private static ThanosInstallRequest thanosInstallOf(Map<String, Object> platform) {
        if (!(platform.get("thanosInstall") instanceof Map<?, ?> m)) {
            return null;
        }
        ThanosInstallRequest cur = new ThanosInstallRequest();
        // 凭据只回填 Secret 所在命名空间和名称，存储端点与桶名另取快照值。
        cur.setNamespace(asString(m.get("namespace")));
        cur.setSecretName(asString(m.get("secretName")));
        cur.setEndpoint(asString(m.get("endpoint")));
        cur.setBucket(asString(m.get("bucket")));
        cur.setInsecureSkipVerify(Boolean.TRUE.equals(m.get("insecureSkipVerify")));
        return cur;
    }

    /** 对象存储以当前工作负载和 S3 服务状态为准，历史安装记录只用于恢复配置。 */
    public boolean seaweedInstalled(String clusterId) {
        return seaweedUnavailableReason(clusterId) == null;
    }

    /**
     * 获取 SeaweedFS 当前不可用的原因。
     *
     * @param clusterId 目标集群标识
     */
    public String seaweedUnavailableReason(String clusterId) {
        // 从对象存储能力标记提取不可用原因，沿用组件门禁的判断口径。
        return ComponentFeatureGuard.unavailableReason(flags(clusterId).get(ComponentFeatureGuard.OBJECT_STORAGE));
    }

    /** {@code __platform.seaweed} → 编辑表单的当前值；没有记录返回 null（表单退回默认容量/副本数） */
    private static SeaweedInstallRequest seaweedOf(Map<String, Object> platform) {
        if (!(platform.get("seaweed") instanceof Map<?, ?> m)) {
            return null;
        }
        SeaweedInstallRequest cur = new SeaweedInstallRequest();
        cur.setStorageClass(asString(m.get("storageClass")));
        cur.setMasterSize(asString(m.get("masterSize")));
        cur.setVolumeSize(asString(m.get("volumeSize")));
        cur.setFilerSize(asString(m.get("filerSize")));
        cur.setMasterReplicas(asInt(m.get("masterReplicas")));
        cur.setVolumeReplicas(asInt(m.get("volumeReplicas")));
        cur.setS3Replicas(asInt(m.get("s3Replicas")));
        cur.setAdminEnabled(m.get("adminEnabled") instanceof Boolean b ? b : null);
        cur.setS3Endpoint(asString(m.get("s3Endpoint")));
        return cur;
    }

    /** {@code __platform.harbor} → 编辑表单的当前值；没有记录返回 null */
    private static HarborInstallRequest harborOf(Map<String, Object> platform) {
        if (!(platform.get("harbor") instanceof Map<?, ?> m)) {
            return null;
        }
        HarborInstallRequest cur = new HarborInstallRequest();
        // 同时恢复暴露方式和各类入口端口，供编辑表单切换配置时使用。
        cur.setExposeMode(asString(m.get("exposeMode")));
        cur.setHost(asString(m.get("host")));
        cur.setNodePort(asInt(m.get("nodePort")));
        cur.setPort(asInt(m.get("port")));
        cur.setDatabaseMode(asString(m.get("databaseMode")));
        cur.setDbHost(asString(m.get("dbHost")));
        cur.setDbPort(asInt(m.get("dbPort")));
        cur.setDbUsername(asString(m.get("dbUsername")));
        cur.setDbName(asString(m.get("dbName")));
        cur.setDbSslMode(asString(m.get("dbSslMode")));
        cur.setRedisMode(asString(m.get("redisMode")));
        cur.setRedisAddr(asString(m.get("redisAddr")));
        cur.setRedisUsername(asString(m.get("redisUsername")));
        cur.setMigrationPaused(Boolean.TRUE.equals(m.get("migrationPaused")));
        // HTTPS 及两套代理配置分别恢复，重试时保留上一次提交的选择。
        cur.setHttps(Boolean.TRUE.equals(m.get("https")));
        cur.setHttpsPort(asInt(m.get("httpsPort")));
        cur.setHttpsNodePort(asInt(m.get("httpsNodePort")));
        cur.setHttpProxy(asString(m.get("httpProxy")));
        cur.setHttpsProxy(asString(m.get("httpsProxy")));
        cur.setNoProxy(asString(m.get("noProxy")));
        return cur;
    }

    /** {@code __platform.otel} → 编辑表单的当前值；没有记录返回 null */    private static OtelInstallRequest otelInstallOf(Map<String, Object> platform) {
        if (!(platform.get("otel") instanceof Map<?, ?> m)) {
            return null;
        }
        OtelInstallRequest cur = new OtelInstallRequest();
        cur.setTempoEndpoint(asString(m.get("tempoEndpoint")));
        cur.setSamplingPercentage(asInt(m.get("samplingPercentage")));
        cur.setGatewayReplicas(asInt(m.get("gatewayReplicas")));
        cur.setLogsEnabled(m.get("logsEnabled") instanceof Boolean b ? b : null);
        cur.setTempoRetention(asString(m.get("tempoRetention")));
        cur.setTempoTlsMode(asString(m.get("tempoTlsMode")));
        // collector 网关的资源（表单回填）
        cur.setGatewayCpuRequest(asString(m.get("gatewayCpuRequest")));
        cur.setGatewayMemoryRequest(asString(m.get("gatewayMemoryRequest")));
        cur.setGatewayCpuLimit(asString(m.get("gatewayCpuLimit")));
        cur.setGatewayMemoryLimit(asString(m.get("gatewayMemoryLimit")));
        // Tempo 存储独立解析桶和凭据引用，缺少该配置块时保持为空。
        cur.setTempoStorage(tempoStorageOf(m.get("tempoStorage")));
        // 日志存储单独读取 ES 连接和证书校验选项，保留旧快照的缺省语义。
        cur.setEs(esOf(m.get("es")));
        return cur;
    }

    private static TempoStorageConfig tempoStorageOf(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            return null;
        }
        TempoStorageConfig out = new TempoStorageConfig();
        // 表单不接收内部桶 ID，重放时由安装处理器读取原快照核验。
        out.setSource(asString(m.get("source")));
        out.setTenantId(asString(m.get("tenantId")));
        out.setBucketName(asString(m.get("bucketName")));
        out.setEndpoint(asString(m.get("endpoint")));
        // 将凭据配置还原为 Secret 的命名空间和名称，表单不接收凭据内容。
        out.setCredentialSecret(secretRefOf(m.get("credentialSecret")));
        out.setInsecureSkipVerify(Boolean.TRUE.equals(m.get("insecureSkipVerify")));
        out.setPlaintext(m.get("plaintext") instanceof Boolean b ? b : null);
        return out;
    }

    private static EsConfig esOf(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            return null;
        }
        EsConfig out = new EsConfig();
        out.setEndpoint(asString(m.get("endpoint")));
        // 从日志存储自己的配置读取凭据引用，与 Tempo 所用的 Secret 分开。
        out.setCredentialSecret(secretRefOf(m.get("credentialSecret")));
        // 只有未记录开关的旧快照沿用跳过校验的历史行为，显式 false 必须保留。
        out.setInsecureSkipVerify(!m.containsKey("insecureSkipVerify")
                || Boolean.TRUE.equals(m.get("insecureSkipVerify")));
        return out;
    }

    private static SecretRef secretRefOf(Object value) {
        if (!(value instanceof Map<?, ?> m)) {
            return null;
        }
        return new SecretRef(asString(m.get("namespace")), asString(m.get("name")));
    }

    private static Integer asInt(Object value) {
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s && !s.isBlank()) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                // 数值格式不合法时按缺失值处理，不把它当成零。
                return null;
            }
        }
        return null;
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    private String profileOf(String clusterId) {
        try {
            return clusterService.requireProfile(clusterId);
        } catch (Exception e) {
            log.warn("读取集群 {} 画像失败，可安装版本按空处理，异常类型={}", clusterId, e.getClass().getSimpleName());
            return null; // recipeOf(code, null) 返回 null → 版本列表为空
        }
    }

    /**
     * 平台可安装的 chart 版本：**只取主 release**（组件本体）。
     *
     * <p>其余 release 是随附底座或依赖（管理集群的 Prometheus = platform-kps 92.10.1
     * + platform-thanos 0.47.2；Istio = istiod 1.31.3 + Gateway API 1.6.2）。把它们的版本混进来，
     * UI 会显示「已装 92.10.1，可升级到 0.47.2」「Istio 1.6.2」—— 不同 chart 的版本根本不可比
     * （2026-10-18 / 2026-10-20 两次实锤）。主 release 由 recipe 的 {@code asPrimary()} 显式标记。
     */
    private static List<String> availableVersions(ComponentRecipe recipe) {
        if (recipe == null || recipe.releases().isEmpty()) {
            return List.of();
        }
        return List.of(ReleaseSpec.primaryChartVersion(recipe.releases()));
    }

    /** 逐个 release 的 chart / 应用版本（同名 release 的多遍安装只列一次，顺序即安装顺序） */
    private static List<ComponentReleaseDTO> releases(ComponentRecipe recipe) {
        if (recipe == null) {
            return List.of();
        }
        Map<String, ComponentReleaseDTO> byName = new LinkedHashMap<>();
        for (ReleaseSpec r : recipe.releases()) {
            byName.putIfAbsent(r.releaseName(), release(r));
        }
        return List.copyOf(byName.values());
    }

    private static ComponentReleaseDTO release(ReleaseSpec r) {
        ComponentReleaseDTO dto = new ComponentReleaseDTO();
        dto.setReleaseName(r.releaseName());
        dto.setNamespace(r.namespace());
        dto.setChartCode(r.chartCode());
        dto.setChartVersion(r.chartVersion());
        dto.setAppVersion(r.appVersion());
        dto.setPrimary(r.primary());
        return dto;
    }

    /** 可编辑配置项（⚙️）：按各 release 声明的 editableValues 展平、同 key 去重 */
    private static List<EditableFieldDTO> editableFields(ComponentRecipe recipe) {
        if (recipe == null) {
            return List.of();
        }
        Map<String, EditableFieldDTO> byKey = new LinkedHashMap<>();
        for (ReleaseSpec r : recipe.releases()) {
            r.editableValues().forEach((key, defaultValue) ->
                    byKey.putIfAbsent(key, field(key, defaultValue)));
        }
        return List.copyOf(byKey.values());
    }

    private static EditableFieldDTO field(String key, Object defaultValue) {
        EditableFieldDTO f = new EditableFieldDTO();
        f.setKey(key);
        f.setLabel(ComponentRecipeCatalog.labelOf(key));
        f.setGroup(ComponentRecipeCatalog.groupOf(key));
        // 先按字段用途识别存储类、容量和资源配置等专用控件，再按默认值选择普通控件。
        f.setType(typeOf(key, defaultValue));
        f.setDefaultValue(defaultValue);
        // 仅为配方目录声明了固定选项的字段附带候选值。
        List<String> options = ComponentRecipeCatalog.optionsOf(key);
        if (!options.isEmpty()) {
            f.setOptions(options);
        }
        return f;
    }

    /**
     * 表单控件类型：存储的两个字段按 key 后缀特判（{@code storageClass} = 集群 StorageClass 下拉，
     * {@code size} = 带单位的容量输入）；{@code resources} 走结构化四格（requests/limits × cpu/memory）；
     * 其余按默认值的 Java 类型。
     */
    private static String typeOf(String key, Object defaultValue) {
        if (MonitoringStorage.isNode(key)) {
            return "node";
        }
        if (key.endsWith(".storageClassName")) {
            return "storageClass";
        }
        // Harbor 的 PVC 字段名是 chart 原生键（storageClass / size），与 Prometheus 那套不同
        if (key.endsWith(".storageClass")) {
            return "storageClass";
        }
        if (key.endsWith(".size")) {
            return "size";
        }
        if (key.endsWith(".requests.storage")) {
            return "size";
        }
        // 资源限制不做 JSON 文本域：前端拆成 requests/limits × cpu/memory 四个输入框，
        // 提交时再拼回 {requests:{cpu,memory}, limits:{cpu,memory}}（key 与 values 路径一致）
        if (key.equals("resources") || key.endsWith(".resources")) {
            return "resources";
        }
        // Service 端口列表：表格编辑器（名称/端口/targetPort/协议/nodePort），不是 JSON 文本域
        if (key.equals("service.ports") || key.endsWith(".service.ports")) {
            return "ports";
        }
        // 应用端口池：起始 / 结束两个数字框（{from,to}；都空 = 停用）
        if (key.endsWith("ingressPortPool")) {
            return "portRange";
        }
        // 时长（Prometheus/Thanos 语法：30d / 12h / 1w）—— 校验格式，不给自由文本
        if (key.endsWith(".retention.resolutionRaw") || key.endsWith(".retention.resolution5m")
                || key.endsWith(".retention.resolution1h")) {
            return "duration";
        }
        // 网格 HBONE 缓冲窗口：values 里是字节数字符串，表单按 MiB 数字框展示（前端负责换算）
        if (HboneWindows.isWindowKey(key)) {
            return "windowMiB";
        }
        // 每连接请求数：values 里同样是字符串（env），表单是整数框
        if (HboneWindows.ZTUNNEL_STREAMS_KEY.equals(key)) {
            return "intString";
        }
        // 枚举字段（候选值集中声明在 recipe 目录里）→ 下拉
        if (!ComponentRecipeCatalog.optionsOf(key).isEmpty()) {
            return "select";
        }
        if (defaultValue instanceof Boolean) {
            return "boolean";
        }
        if (defaultValue instanceof Number) {
            return "number";
        }
        if (defaultValue instanceof Map || defaultValue instanceof List) {
            return "json";
        }
        return "string";
    }

    /** 四态合成：**探测失败 = UNKNOWN，不是 NOT_INSTALLED**（集群断开时说"没装"是本仓修过的坑） */
    private ComponentStatusDTO compose(ComponentDef def, Map<String, WorkloadProbeResultDTO> byCode,
                                       Map<String, List<String>> groups, String profile) {
        ComponentStatusDTO s = new ComponentStatusDTO();
        s.setCode(def.code());
        s.setName(def.name());
        s.setExtensionGroups(def.extensionGroups());
        s.setFeatures(def.features());
        // 按组件编码与集群画像选择配方，后续版本、发布清单和表单均以此为准。
        ComponentRecipe recipe = recipes.recipeOf(def.code(), profile);
        // 与提交校验使用同一画像的配方。探测状态和用户权限不改变共享缓存中的操作范围。
        s.setSupportedActions(recipe == null ? List.of() : List.copyOf(recipe.supportedActions()));
        // 组件版本只取主发布的 Chart 版本，避免把随附组件纳入升级比较。
        s.setAvailableVersions(availableVersions(recipe));
        // 按安装顺序列出各发布的版本，同名发布多次执行时只展示一次。
        s.setReleases(releases(recipe));
        // 合并各发布声明的可编辑字段，按配置键去重生成表单。
        s.setEditableFields(editableFields(recipe));
        s.setPlatformAlerting(recipe != null && recipe.platformAlerting());
        if (s.isPlatformAlerting()) {
            // 从告警网关配置解析候选地址，只有唯一候选时才自动选为默认地址。
            List<String> endpoints = AlertGateway.endpoints(alertGatewayUrls);
            s.setAlertGatewayUrls(endpoints);
            if (endpoints.size() == 1) {
                s.setDefaultAlertWebhookUrl(endpoints.getFirst());
            }
        }
        boolean thanosRemoteWrite = recipe != null && recipe.thanosRemoteWrite();
        s.setThanosRemoteWrite(thanosRemoteWrite);
        // 表单预填只来自画像默认值（管理集群 = 集群内 receive）；业务集群的跨集群入口由用户填
        s.setDefaultThanosReceiveUrl(!thanosRemoteWrite ? null : recipe.thanosReceiveDefault());
        s.setThanosInstall(recipe != null && recipe.thanosInstall());
        s.setCalicoNetwork(recipe != null && recipe.calicoNetwork());
        // 镜像能否指到平台 Harbor：自举类组件（calico）固定官方，安装表单里不给「平台 Harbor」这个选项。
        // 名单与 k8s-server 的改写跳过是同一个来源 —— ImageMirroring
        s.setImageMirroring(recipe == null || recipe.releases().stream()
                .noneMatch(r -> ImageMirroring.officialOnlyChart(r.chartCode())));
        s.setTektonProfile(recipe != null && recipe.tektonProfile());
        s.setDefaultTektonProfile(recipe != null && recipe.tektonProfile()
                ? ComponentRecipeCatalog.DEFAULT_TEKTON_PROFILE : null);
        OtelRecipe otel = recipe == null ? null : recipe.otel();
        s.setOtelInstrumentation(otel != null && otel.instrumentation());
        s.setTempoInstall(otel != null && otel.tempoInstall());
        s.setTempoRemoteWrite(otel != null && otel.tempoRemoteWrite());
        s.setDefaultTempoEndpoint(otel == null ? null : otel.tempoEndpointDefault());
        s.setSeaweedStorage(recipe != null && recipe.seaweedStorage());
        s.setHarborRegistry(recipe != null && recipe.harborRegistry());

        // capability 列为空 = 未探测（既有口径）—— 不猜"没装"。这是**全局**判据：
        // 它对将来可能出现的"只有工作负载判据"的组件同样成立，否则同一集群里会出现
        // 一半"未探测"、一半"没装"的自相矛盾（spec §3.2）。
        if ("gpu-operator".equals(def.code()) || groups.isEmpty()) {
            s.setState(UNKNOWN);
            s.setDetail("尚未探测集群 API 能力");
            return s;
        }

        boolean groupHit = def.apiGroup() != null && groups.containsKey(def.apiGroup());
        WorkloadProbeResultDTO w = byCode.get(def.code());

        if (w != null && w.getError() != null) {
            s.setState(UNKNOWN);
            // 旧执行面可能在单项错误里返回集群原文。只有约定的提示可以进入共享状态缓存。
            String reason = switch (w.getError()) {
                case INCOMPLETE_PROBE -> INCOMPLETE_PROBE;
                case WorkloadProbeResultDTO.CONNECTION_REFUSED -> WorkloadProbeResultDTO.CONNECTION_REFUSED;
                default -> WorkloadProbeResultDTO.READ_FAILED;
            };
            s.setDetail("探测失败：" + reason);
            return s;
        }
        // ⭐ 有活判据（工作负载 / CRD 探测）时它是**唯一权威**。API group 来自 DB 快照，
        //    而 Helm 卸载**不删 CRD**、capability 快照也不会自己刷新 ——"group 还在"
        //    永远不代表组件还在跑。2026-10-18 实测：`helm uninstall` 旧 Prometheus 后，
        //    monitor 下已无 Deployment，group 却因 10 个残留 CRD 仍在，页面仍显示「已安装且健康」。
        if (w != null && !w.isFound()) {
            s.setState(NOT_INSTALLED);
            s.setDetail(notFoundDetail(w, def, groupHit));
            return s;
        }
        if (w == null && !groupHit) {
            s.setState(NOT_INSTALLED);
            s.setDetail("在所有判据上都没命中");
            return s;
        }
        if (w != null) {
            s.setNamespace(w.getNamespace());
            s.setVersion(w.getVersion());
            s.setWorkloadKind(w.getKind());
            s.setWorkloadName(w.getName());
            s.setReady(w.getReady());
            s.setDesired(w.getDesired());
            s.setDetail(w.getDetail());
        }
        // ⚠️ desired == 0 判不健康：被 scale 到 0 的组件没在跑，不是"健康"。
        //    desired == null = 这条判据没有副本语义（纯 CRD 组件）→ 命中即健康。
        if (w != null && !"crd".equals(w.getKind()) && (w.getDesired() == null || w.getReady() == null)) {
            s.setState(UNKNOWN);
            s.setDetail("工作负载副本数不完整，请重新探测");
            return s;
        }
        boolean healthy = w == null || "crd".equals(w.getKind())
                || (w.getDesired() > 0 && w.getReady() >= w.getDesired());
        s.setState(healthy ? HEALTHY : UNHEALTHY);
        return s;
    }

    /**
     * 活判据没命中时的详情。若 capability 快照里还留着这个 group，要点明那是 **CRD 残留**
     * （Helm 卸载不删 CRD），否则用户排障时看不出"以前为什么显示已安装"。
     */
    private static String notFoundDetail(WorkloadProbeResultDTO w, ComponentDef def, boolean groupHit) {
        String base = w.getDetail() != null ? w.getDetail() : "在平台已知的位置没有找到";
        if (!groupHit) {
            return base;
        }
        return base + "（API group " + def.apiGroup()
                + " 仍在：Helm 卸载不删除 CRD，不代表组件还在运行）";
    }

    private static WorkloadProbeResultDTO incompleteResult(WorkloadProbeTargetDTO t) {
        return errorResult(t, INCOMPLETE_PROBE);
    }

    private static WorkloadProbeResultDTO errorResult(WorkloadProbeTargetDTO t, String error) {
        WorkloadProbeResultDTO r = new WorkloadProbeResultDTO();
        r.setNamespace(t.getNamespace());
        r.setKind(t.getKind());
        r.setFound(false);
        r.setError(error);
        return r;
    }

    private static WorkloadProbeTargetDTO targetOf(ComponentProbe p) {
        WorkloadProbeTargetDTO t = new WorkloadProbeTargetDTO();
        t.setNamespace(p.namespace());
        t.setKind(p.kind());
        t.setImageRepo(p.imageRepo());
        t.setName(p.name());
        // CRD 判据要带上"读哪个标签"；漏了它只能靠 *bundle-version 兜底（能跑，但显式配置失效）
        t.setVersionLabel(p.versionLabel());
        return t;
    }

    /** 同一优先级保留目录中先出现的候选。读取失败或缺项时，其他位置的未命中无法证明组件不存在。 */
    private static WorkloadProbeResultDTO prefer(WorkloadProbeResultDTO a, WorkloadProbeResultDTO b) {
        if (a.isFound() && a.getError() == null) {
            return a;
        }
        if (b.isFound() && b.getError() == null) {
            return b;
        }
        return a.getError() == null && b.getError() != null ? b : a;
    }

    private static void addWarning(Map<String, String> warnings, String feature, String label, WorkloadProbeResultDTO result) {
        String warning = partialWarning(label, result.getReady(), result.getDesired(), "daemonset".equals(result.getKind()));
        if (warning != null) {
            warnings.merge(feature, warning, ComponentFeatureGuard::mergeWarnings);
        }
    }

    /** 管理页保留实际就绪状态。只有明确存在可服务副本时才放行部分就绪的工作负载。 */
    static boolean canServe(ComponentStatusDTO row) {
        return row != null && (HEALTHY.equals(row.getState())
                || (UNHEALTHY.equals(row.getState()) && serving(row.getReady(), row.getDesired())));
    }

    /** 先核对组件运行状态，再返回目标能力的阻断原因，可用时返回 null。 */
    public static String reasonOf(ComponentStatusDTO row, String name, String feature) {
        String state = row == null ? UNKNOWN : row.getState();
        if (NOT_INSTALLED.equals(state)) {
            return "当前集群未安装 " + name + "，请先安装该组件";
        }
        if (UNHEALTHY.equals(state) && !canServe(row)) {
            return name + " 运行异常，请检查组件状态";
        }
        if (!canServe(row)) {
            return "暂时无法获取 " + name + " 状态，请重新探测";
        }
        return row.getFeatureBlocks() == null ? null : row.getFeatureBlocks().get(feature);
    }
}
