package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.GatewayListenerRules;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.StatusCause;
import io.fabric8.kubernetes.api.model.StatusDetails;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.extern.slf4j.Slf4j;

import java.util.List;
import java.util.Map;

import static com.coding.k8sserver.components.ExternalGatewayObjects.CRD;
import static com.coding.k8sserver.components.ExternalGatewayObjects.NAME;
import static com.coding.k8sserver.components.ExternalGatewayObjects.NAMESPACE;
import static com.coding.k8sserver.components.install.InstallSecrets.isBlank;

/** Istio 和 Harbor 共用的外部网关预检与写入。两种安装操作独立执行，提交时以集群资源版本为准。 */
@Slf4j
final class ExternalGatewayReconciler {
    private static final int MAX_ATTEMPTS = 3;
    private static final String HARBOR_PORT_REQUIRED =
            "Harbor HTTPS 路由要求 external-gateway Service 保留 TCP 443 并转发至 443";

    private ExternalGatewayReconciler() {
    }

    /** 只读检查，兼容未携带监听计划的旧请求。首次安装 Istio 时 Gateway CRD 可能尚未创建。 */
    static void preflight(KubernetesClientFactory factory, ComponentInstallRequestDTO request, boolean harbor) {
        String chart = harbor ? "harbor" : "istio-gateway";
        for (ReleaseInstallSpecDTO release : request.getReleases()) {
            if (!chart.equals(release.getChartCode()) || release.getGatewayListeners() == null) {
                continue;
            }
            // 先校验本次提交的监听器，再结合现有网关检查两方配置是否冲突。
            GatewayListenerRules.validate(release.getGatewayListeners(), harbor);
            try {
                // 按当前网关合并监听器，涉及 Harbor 时还要核对入口 Service 的端口映射。
                checkPlan(factory.getAdminClient(request.getClusterId()), release, harbor);
            } catch (KubernetesClientException failure) {
                log.warn("集群 {} 预检 external-gateway 失败，状态码 {}", request.getClusterId(), failure.getCode());
                throw invalid("无法检查 external-gateway，请核对网关和入口 Service 的读取权限后重试");
            }
        }
    }

    private static void checkPlan(KubernetesClient client, ReleaseInstallSpecDTO release, boolean harbor) {
        if (!hasGatewayApi(client)) {
            return;
        }
        GenericKubernetesResource current = read(client, NAMESPACE, NAME);
        // Istio 将更新 Service，用计划端口预检。Harbor 不修改 Service，检查线上映射。
        List<Map<String, Object>> combined = combine(current, release.getGatewayListeners(), harbor, true);
        if (combined.stream().anyMatch(ExternalGatewayObjects::isHarbor)) {
            requireHarborPort(client, harbor ? null : release);
        }
    }

    /** 只重试版本冲突，拒绝把上一次读取的监听、授权或证书直接重发。 */
    static boolean apply(KubernetesClientFactory factory, ExternalGatewayRequestDTO request) {
        boolean merge = Boolean.TRUE.equals(request.getMerge());
        boolean clear = Boolean.TRUE.equals(request.getClearManagedListeners());
        boolean platform = NAMESPACE.equals(request.getNamespace()) && NAME.equals(request.getName());
        validateRequest(request, platform, merge, clear);
        KubernetesClient client = factory.getAdminClient(request.getClusterId());
        if (!hasGatewayApi(client)) {
            return clear;
        }
        for (int attempt = 1; ; attempt++) {
            // 冲突后重新读取，不能沿用上一次的 UID、监听和证书配置。
            GenericKubernetesResource current = read(client, request.getNamespace(), request.getName());
            try {
                // 基于本轮快照合并监听并写回，平台网关还需验证现有对象的归属。
                reconcile(client, request, current, platform, merge);
                return true;
            } catch (KubernetesClientException failure) {
                // 只重试版本冲突和创建时的特定版本字段错误，其他失败或达到次数上限时直接抛出。
                retryConflict(failure, attempt, current == null);
            }
        }
    }

    /** 普通版本竞争返回 409。首次 SSA 遇到同名新对象时，CRD 会把版本 0 视为缺少更新版本。 */
    private static void retryConflict(KubernetesClientException failure, int attempt, boolean creating) {
        boolean conflict = failure.getCode() == 409 || creating && createConflict(failure);
        if (!conflict || attempt >= MAX_ATTEMPTS) {
            throw failure;
        }
    }

    /** 只识别创建时单独的版本字段错误，监听参数或其他字段的 422 必须原样失败。 */
    private static boolean createConflict(KubernetesClientException failure) {
        if (failure.getCode() != 422 || failure.getStatus() == null) {
            return false;
        }
        StatusDetails details = failure.getStatus().getDetails();
        if (details == null || details.getCauses() == null || details.getCauses().size() != 1) {
            return false;
        }
        StatusCause cause = details.getCauses().getFirst();
        return "metadata.resourceVersion".equals(cause.getField()) && "FieldValueInvalid".equals(cause.getReason());
    }

    private static void validateRequest(ExternalGatewayRequestDTO request, boolean platform,
                                        boolean merge, boolean clear) {
        if (isBlank(request.getNamespace()) || isBlank(request.getName()) || isBlank(request.getServiceName())
                || request.getListeners() == null || request.getListeners().isEmpty() != clear) {
            throw invalid("external-gateway 参数不完整");
        }
        if (platform && !NAME.equals(request.getServiceName())) {
            throw invalid("平台 external-gateway 不能绑定其他 Service");
        }
        if (request.getIstioHttps() != null && (merge || !platform)) {
            throw invalid("只有 Istio 组件可配置应用网关 HTTPS 证书");
        }
        if (clear && (!platform || request.getMerge() == null
                || request.getIstioHttps() != null || request.getAllowedListenerLabels() != null)) {
            throw invalid("清理平台网关监听必须明确组件归属，不能同时修改应用端口池或 HTTPS 配置");
        }
        if (platform && merge && request.getAllowedListenerLabels() != null) {
            throw invalid("Harbor 不可修改应用端口池授权");
        }
        if (!clear) {
            GatewayListenerRules.validate(request.getListeners(), platform && merge);
        }
    }

    /** 按组件归属计算完整监听，再用同一版本写入或删除。 */
    private static void reconcile(KubernetesClient client, ExternalGatewayRequestDTO request,
                                  GenericKubernetesResource current, boolean platform, boolean merge) {
        boolean clear = Boolean.TRUE.equals(request.getClearManagedListeners());

        if (clear && current == null) {
            return;
        }
        List<Map<String, Object>> specs = combine(current, request.getListeners(), merge, platform);
        if (clear && merge && specs.equals(ExternalGatewayObjects.listenersOf(current))) {
            // Harbor 已经退出或从未接入，不能让重复清理改写 Istio 配置。
            return;
        }
        if (specs.isEmpty()) {
            // Gateway API 不接受空监听列表，仅在已确认平台归属且没有其他监听时删除。
            deleteEmptyGateway(client, current, merge);
            return;
        }
        if (platform && specs.stream().anyMatch(ExternalGatewayObjects::isHarbor)) {
            // 在每次提交前重新确认 Service，避免使用预检之后已变化的端口映射。
            requireHarborPort(client, null);
        }
        write(client, request, current, specs, merge);
    }

    /** 预检与实际提交共用同一套合并规则。没有已安装的父网关时不能单独为 Harbor 创建。 */
    private static List<Map<String, Object>> combine(GenericKubernetesResource current,
                                                     List<GatewayListenerDTO> listeners,
                                                     boolean merge, boolean platform) {
        if (platform && current == null && merge) {
            throw invalid("请先安装并配置 Istio external-gateway，再启用 Harbor HTTPS 路由");
        }
        if (platform && current != null) {
            Map<String, String> labels = current.getMetadata().getLabels();
            if (labels == null || !"true".equals(labels.get("platform.coding/managed"))
                    || !"istio".equals(labels.get("platform.coding/component"))) {
                throw invalid("现有 external-gateway 不属于平台 Istio，不能接管或清理");
            }
        }
        List<Map<String, Object>> incoming = ExternalGatewayObjects.listenerSpecs(listeners);
        if (!platform && !merge) {
            return incoming;
        }
        // 合并模式只调整 Harbor 监听，平台网关全量更新时保留已识别的 Harbor 监听。
        return ExternalGatewayObjects.reconcileListeners(current, incoming, merge);
    }

    private static void write(KubernetesClient client, ExternalGatewayRequestDTO request,
                              GenericKubernetesResource current, List<Map<String, Object>> specs, boolean merge) {
        // 合并只改变 Harbor 监听，从本轮读取的 Gateway 继承应用证书及端口池授权。
        AppGatewayHttps.Settings https = merge ? ExternalGatewayObjects.configuredHttps(current) : request.getIstioHttps();
        Map<String, String> labels = request.getAllowedListenerLabels();
        if (merge && (labels == null || labels.isEmpty())) {
            labels = ExternalGatewayObjects.allowedListenerLabelsOf(current);
        }
        GenericKubernetesResource gateway = ExternalGatewayObjects.buildWithSpecs(request.getNamespace(),
                request.getName(), request.getServiceName(), specs, labels);
        ExternalGatewayObjects.setApplicationHttps(gateway, https);
        if (current == null) {
            // 首次 SSA 指定版本 0，禁止把刚创建的同名 Gateway 当作无条件更新的目标。
            gateway.getMetadata().setResourceVersion("0");
        } else {
            // 版本约束并发更新，UID 阻止读取后原对象已删除时 SSA 把旧网关重新创建出来。
            gateway.getMetadata().setUid(current.getMetadata().getUid());
            gateway.getMetadata().setResourceVersion(current.getMetadata().getResourceVersion());
        }

        client.genericKubernetesResources(CRD).inNamespace(request.getNamespace()).resource(gateway)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
    }

    private static void deleteEmptyGateway(KubernetesClient client, GenericKubernetesResource current, boolean merge) {
        if (ExternalGatewayObjects.configuredHttps(current) != null
                || merge && ExternalGatewayObjects.allowedListenerLabelsOf(current) != null) {
            throw invalid("应用入口依赖 external-gateway，不能移除最后一条监听");
        }
        // 删除条件随请求交给 Kubernetes，若此时其他组件新增监听，409 后必须重新合并。
        client.genericKubernetesResources(CRD).inNamespace(NAMESPACE).resource(current)
                .lockResourceVersion().delete();
    }

    private static GenericKubernetesResource read(KubernetesClient client, String namespace, String name) {
        GenericKubernetesResource current = client.genericKubernetesResources(CRD)
                .inNamespace(namespace).withName(name).get();
        if (current != null && (current.getMetadata() == null || isBlank(current.getMetadata().getUid())
                || isBlank(current.getMetadata().getResourceVersion())
                || current.getMetadata().getDeletionTimestamp() != null)) {
            throw invalid("无法确认 Gateway 的当前版本或资源正在删除，请稍后重试");
        }
        return current;
    }

    private static boolean hasGatewayApi(KubernetesClient client) {
        return client.apiextensions().v1().customResourceDefinitions()
                .withName(ExternalGatewayObjects.CRD_NAME).get() != null;
    }

    /** 计划值来自经过平台过滤的 Helm Service 端口表，执行后只信任 Kubernetes 中的实时映射。 */
    private static void requireHarborPort(KubernetesClient client, ReleaseInstallSpecDTO plan) {
        if (plan != null) {
            Map<String, Object> values = plan.getValues();
            if (values == null || !(values.get("service") instanceof Map<?, ?> service)
                    || !(service.get("ports") instanceof List<?> ports)
                    || ports.stream().noneMatch(ExternalGatewayReconciler::planned443)) {
                throw invalid(HARBOR_PORT_REQUIRED);
            }
            return;
        }
        Service service = client.services().inNamespace(NAMESPACE).withName(NAME).get();
        if (service == null || service.getSpec() == null || service.getSpec().getPorts() == null
                || service.getSpec().getPorts().stream().noneMatch(ExternalGatewayReconciler::live443)) {
            throw invalid(HARBOR_PORT_REQUIRED);
        }
    }

    private static boolean planned443(Object value) {
        return value instanceof Map<?, ?> row && row.get("port") instanceof Number port && port.doubleValue() == 443
                && (row.get("protocol") == null || "TCP".equals(row.get("protocol")))
                && (row.get("targetPort") == null || row.get("targetPort") instanceof Number target && target.doubleValue() == 443);
    }

    private static boolean live443(ServicePort port) {
        IntOrString target = port.getTargetPort();
        return Integer.valueOf(443).equals(port.getPort())
                && (port.getProtocol() == null || "TCP".equals(port.getProtocol()))
                && (target == null || Integer.valueOf(443).equals(target.getIntVal()));
    }

    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
