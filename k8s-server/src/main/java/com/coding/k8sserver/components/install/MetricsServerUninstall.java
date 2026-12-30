package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.MetricsServerPlan;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedUninstall;
import com.coding.k8sserver.helm.HelmResult;
import io.fabric8.kubernetes.api.model.APIService;
import io.fabric8.kubernetes.api.model.APIServiceSpec;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServiceReference;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.RequiredArgsConstructor;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.function.Supplier;

import static com.coding.common.models.k8s.dto.MetricsServerPlan.NAME;
import static com.coding.common.models.k8s.dto.MetricsServerPlan.NS;

/** 每次卸载独立核对 metrics-server 的发布历史、Chart 资源和资源指标使用方。只由 Helm 删除发布。 */
@RequiredArgsConstructor
final class MetricsServerUninstall implements ManagedUninstall {
    private static final ComponentReleaseGuard GUARD =
            new ComponentReleaseGuard(NAME, NAME, MetricsServerPlan.UNINSTALL_TARGET);
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String API_NAME = "v1beta1.metrics.k8s.io";
    private static final Integer HTTPS_PORT = 443;
    private static final Map<String, String> SELECTOR = Map.of(
            "app.kubernetes.io/name", NAME, "app.kubernetes.io/instance", MetricsServerPlan.RELEASE);
    private static final Map<String, String> INDEPENDENT_METRICS =
            Map.of("Pods", "pods", "Object", "object", "External", "external");
    private static final String SYSTEM_ROLE = "system:metrics-server";
    private static final String READER_ROLE = "system:metrics-server-aggregated-reader";
    private static final String DELEGATOR = "metrics-server:system:auth-delegator";
    private static final String AUTH_READER = "metrics-server-auth-reader";

    private final KubernetesClient client;
    private final String cluster;
    private String checkedRevision;

    @Override
    public String revision() {
        // 预检和排队后的执行各自读取一次。公共流程还会和用户确认时的摘要比对。
        checkedRevision = snapshot();
        return checkedRevision;
    }

    @Override
    public HelmResult uninstall(Supplier<HelmResult> helm) {
        // 获取 Helm 凭据期间也可能新增 HPA 或发生同名替换，写入前再次读取全部保护条件。
        if (checkedRevision == null || !checkedRevision.equals(snapshot())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "metrics-server 发布已变化，请重新预检");
        }
        return helm.get();
    }

    @Override
    public String uninstallWarning() {
        return null;
    }

    /** 只将发布和受管对象的身份版本纳入摘要。HPA 每次重新判断，独立指标的状态更新不影响确认。 */
    private String snapshot() {
        // 记录所有修订，防止只凭最后一条平台标签接管曾由外部管理的同名发布。
        Map<Long, String> history = releaseHistory();
        List<String> versions = new ArrayList<>();
        // 记录平台工作负载的身份，防止同名 Deployment 被替换。
        Deployment deployment = client.apps().deployments().inNamespace(NS).withName(NAME).get();
        versions.add(owned(deployment, "Deployment", NAME, NS));
        // 同名 Service 可能归其他发布管理，单独核对并记录版本。
        Service service = client.services().inNamespace(NS).withName(NAME).get();
        versions.add(owned(service, "Service", NAME, NS));
        // 归属注解不能证明 Service 当前仍将流量发往该 Deployment 的 Pod。
        checkBackend(deployment, service);
        // 聚合 API 是集群级资源，除归属外还要核对当前提供指标的后端。
        versions.add(apiServiceVersion());
        // Helm 还会删除服务账号和授权，任一共享名称已被其他发布接管都应阻断。
        collectAccessVersions(versions);
        // 最后检查全局 HPA，缩短检查依赖与实际调用 Helm 之间的间隔。
        requireIndependentAutoscalers();
        // 固定对象按上述顺序写入摘要，发布历史按修订号排序，不包含 Secret 数据及 HPA 内容。
        return ComponentUninstallCheck.digest(JSON.writeValueAsString(List.of(history, versions)));
    }

    /** 核对每一条发布，当前修订必须能证明存在已部署的发布或失败的安装。 */
    private Map<Long, String> releaseHistory() {
        Map<Long, String> versions = new TreeMap<>();
        long latest = 0;
        String state = null;
        for (Secret secret : GUARD.history(client)) {
            // 用真实修订号比较新旧，不依赖列表顺序，也不能让重复记录覆盖先前的版本。
            long number = GUARD.revision(secret, cluster, true);
            ObjectMeta meta = secret.getMetadata();
            if (versions.putIfAbsent(number, GUARD.versionOf(meta)) != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "metrics-server 发布修订重复，请核对 Helm 发布");
            }
            if (number > latest) {
                latest = number;
                state = meta.getLabels().get("status");
            }
        }
        // 历史中只剩被替代的修订时无法确定当前发布。失败安装仍需通过完整的现场归属检查。
        if (!"deployed".equals(state) && !"failed".equals(state)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "没有可核实的 metrics-server 当前发布，不能卸载");
        }
        return versions;
    }

    /** 同名服务的选择器或 Pod 模板可能被替换。即使发布注解没变，也要确认指标流量仍指向本组件。 */
    private static void checkBackend(Deployment deployment, Service service) {
        PodTemplateSpec template = deployment.getSpec() == null ? null : deployment.getSpec().getTemplate();
        if (template == null || template.getSpec() == null || template.getMetadata() == null
                || !NAME.equals(template.getSpec().getServiceAccountName())
                || template.getMetadata().getLabels() == null
                || !template.getMetadata().getLabels().entrySet().containsAll(SELECTOR.entrySet())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "metrics-server Pod 模板与平台发布不匹配，不能卸载");
        }
        ServiceSpec spec = service.getSpec();
        if (spec == null || !SELECTOR.equals(spec.getSelector()) || spec.getPorts() == null
                || spec.getPorts().stream().noneMatch(port -> HTTPS_PORT.equals(port.getPort()))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "metrics-server Service 的选择器或端口已变化，不能卸载");
        }
    }

    private String apiServiceVersion() {
        APIService api = client.apiServices().withName(API_NAME).get();
        // 先确认 APIService 本身可识别，再判断目标服务是否已切到其他提供方。
        String version = owned(api, "APIService", API_NAME, null);
        APIServiceSpec spec = api.getSpec();
        ServiceReference backend = spec == null ? null : spec.getService();
        if (backend == null || !"metrics.k8s.io".equals(spec.getGroup()) || !"v1beta1".equals(spec.getVersion())
                || !NAME.equals(backend.getName()) || !NS.equals(backend.getNamespace())
                || !HTTPS_PORT.equals(backend.getPort())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "指标 APIService 与平台 metrics-server 不匹配，不能卸载");
        }
        return version;
    }

    /** 只检查内置 Chart 创建的授权对象，不接管绑定所引用的集群内置角色。 */
    private void collectAccessVersions(List<String> versions) {
        // 确认 kube-system 中运行指标采集 Pod 的服务账号。
        versions.add(owned(client.serviceAccounts().inNamespace(NS).withName(NAME).get(), "ServiceAccount", NAME, NS));
        // 认证配置的读取权限来自命名空间内的绑定。
        versions.add(owned(client.rbac().roleBindings().inNamespace(NS).withName(AUTH_READER).get(),
                "RoleBinding", AUTH_READER, NS));
        // 核对采集节点与 Pod 指标所用的集群角色。
        versions.add(owned(client.rbac().clusterRoles().withName(SYSTEM_ROLE).get(), "ClusterRole", SYSTEM_ROLE, null));
        // 聚合角色为其他用户提供指标读取权限，也属于该发布。
        versions.add(owned(client.rbac().clusterRoles().withName(READER_ROLE).get(), "ClusterRole", READER_ROLE, null));
        // 核对授予服务账号采集权限的绑定。
        versions.add(owned(client.rbac().clusterRoleBindings().withName(SYSTEM_ROLE).get(),
                "ClusterRoleBinding", SYSTEM_ROLE, null));
        // 委托认证只检查 Chart 创建的绑定，不删除系统自带的被引用角色。
        versions.add(owned(client.rbac().clusterRoleBindings().withName(DELEGATOR).get(),
                "ClusterRoleBinding", DELEGATOR, null));
    }

    /** 集群级对象没有自身命名空间，其发布注解仍须指向 kube-system。 */
    private static String owned(HasMetadata object, String kind, String name, String namespace) {
        ObjectMeta meta = object == null ? null : object.getMetadata();
        if (!GUARD.owns(meta) || !kind.equals(object.getKind()) || !name.equals(meta.getName())
                || !Objects.equals(namespace, meta.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "无法核实 metrics-server " + kind + " " + name + " 的发布归属");
        }
        return GUARD.versionOf(meta);
    }

    /** HPA 可位于任意租户命名空间。v2 列表不可用或存在未读分页时不能确认没有依赖。 */
    private void requireIndependentAutoscalers() {
        JsonNode page;
        try {
            // Fabric8 的列表类型会将缺失的 items 初始化为空集合。保留原始响应结构，区分空列表和残缺响应。
            page = JSON.readTree(client.raw("/apis/autoscaling/v2/horizontalpodautoscalers"));
        } catch (KubernetesClientException | JacksonException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "无法读取集群全部 HPA，请核对权限和连接", failure);
        }
        if (!completeHpaPage(page)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "HPA 列表不完整，请核实全部命名空间后再试");
        }
        for (JsonNode hpa : page.path("items")) {
            // 逐个检查，不能只看首个 HPA 或首条指标。只要一项依赖资源指标就不能卸载。
            checkMetrics(hpa);
        }
    }

    /** 分页信息缺省时允许完整列表。若明确标注了分片或未读项，或字段类型异常，就不能证明检查覆盖了全局。 */
    private static boolean completeHpaPage(JsonNode page) {
        if (page == null || !"autoscaling/v2".equals(page.path("apiVersion").asString(""))
                || !"HorizontalPodAutoscalerList".equals(page.path("kind").asString(""))
                || !page.path("items").isArray()) {
            return false;
        }
        JsonNode metadata = page.path("metadata");
        if (metadata.isMissingNode()) {
            return true;
        }
        JsonNode token = metadata.path("continue");
        JsonNode remaining = metadata.path("remainingItemCount");
        return metadata.isObject() && !metadata.hasNonNull("shardInfo")
                && (token.isMissingNode() || token.isString() && token.asString().isEmpty())
                && (remaining.isMissingNode() || remaining.isIntegralNumber() && remaining.asLong(-1) == 0);
    }

    /** 资源指标由当前发布提供，无法识别的来源也不能直接判断为独立。 */
    private static void checkMetrics(JsonNode hpa) {
        if (!hpa.path("spec").isObject() || hpa.at("/metadata/name").asString("").isBlank()
                || hpa.at("/metadata/namespace").asString("").isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无法核实 HPA 指标来源，不能卸载 metrics-server");
        }
        JsonNode metrics = hpa.at("/spec/metrics");
        // 未声明指标时默认依赖 CPU。容器级资源指标也通过 metrics.k8s.io 获取。
        if (!metrics.isArray() || metrics.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "存在未明确指标的 HPA，请先核查默认 CPU 指标依赖");
        }
        for (JsonNode metric : metrics) {
            String type = metric.path("type").asString("");
            if ("Resource".equals(type) || "ContainerResource".equals(type)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "存在使用资源指标的 HPA，请先迁移后再卸载");
            }
            if (!isIndependentMetric(metric, type)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "HPA 指标来源不明确，不能卸载 metrics-server");
            }
        }
    }

    /** 只放行来源明确且与类型一致的自定义、外部指标，不能用混杂的字段掩盖资源指标依赖。 */
    private static boolean isIndependentMetric(JsonNode metric, String type) {
        String source = INDEPENDENT_METRICS.get(type);
        if (source == null || metric.hasNonNull("resource") || metric.hasNonNull("containerResource")) {
            return false;
        }
        // 同一项只能声明一种来源，且该来源必须包含具体指标名。
        JsonNode name = metric.path(source).at("/metric/name");
        return name.isString() && !name.asString().isBlank()
                && INDEPENDENT_METRICS.values().stream().filter(metric::hasNonNull).count() == 1;
    }
}
