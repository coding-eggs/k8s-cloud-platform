package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.OtelEsSecretRequestDTO;
import com.coding.common.models.k8s.dto.OtelServiceMonitorRequestDTO;
import com.coding.common.models.k8s.dto.OtelTelemetryRequestDTO;
import com.coding.common.models.k8s.dto.OtelTelemetryStateDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.common.models.k8s.dto.TempoObjstoreRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8sserver.components.OtelEsSecretObjects;
import com.coding.k8sserver.components.OtelServiceMonitorObjects;
import com.coding.k8sserver.components.OtelTelemetryObjects;
import com.coding.k8sserver.components.SecretConsumers;
import com.coding.k8sserver.components.TempoObjstoreObjects;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;

import static com.coding.k8sserver.components.install.InstallSecrets.isBlank;
import static com.coding.k8sserver.components.install.InstallSecrets.rollSecretConsumers;

/** 处理 OpenTelemetry 两阶段引导、Tempo 和采集器凭据、监控及链路追踪对象。 */
@Component("otel-operator")
@Slf4j
@RequiredArgsConstructor
public final class OtelLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    @Override
    public List<ComponentUninstallTarget> uninstallTargets() {
        return List.of(ComponentReleases.OTEL);
    }

    @Override
    public ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        // 管理集群的配方还包含共享 Tempo，执行面也必须独立核实是业务集群。
        return new ConditionalUninstall(clientFactory, request, target, "opentelemetry-operator", true,
                OtelUninstall::check);
    }

    @Override
    public boolean isBootstrap(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO release) {
        // 只有首尾成对且末次发布携带自定义对象时，首条发布才可依据安装历史跳过。
        return OperatorBootstrap.matches("otel-operator", request, release);
    }

    /** 把直接提供或从现有 Secret 获取的凭据写成 Tempo 所需的环境变量。 */
    public void tempoObjstore(TempoObjstoreRequestDTO request) {
        if (isBlank(request.getTargetNamespace()) || isBlank(request.getTargetSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Tempo 对象存储参数不完整");
        }
        String[] credentials;
        if (!isBlank(request.getAccessKey()) && !isBlank(request.getSecretKey())) {
            // 平台对象存储模式：platform-api 已经拿到了刚发放的凭据，不用再读来源 Secret
            credentials = new String[]{request.getAccessKey(), request.getSecretKey()};
        } else {
            if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "Tempo 对象存储参数不完整");
            }
            // 表单只提供来源位置时，按 Thanos 相同的键对约定读取凭据。
            credentials = InstallSecrets.credentials(clientFactory.getAdminClient(request.getClusterId()),
                    request.getNamespace(), request.getSecretName());
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 把两种凭据来源统一转换为 Tempo 启动时需要的环境变量。
        Secret target = TempoObjstoreObjects.build(credentials[0], credentials[1],
                request.getTargetNamespace(), request.getTargetSecretName());
        // 仅写入目标 Secret，保留外部存储提供的原始凭据。
        client.secrets().inNamespace(request.getTargetNamespace())
                .resource(target)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        // Tempo 的凭证走 extraEnvFrom（`-config.expand-env=true` 在启动时展开），换凭证同样要滚动；
        // 改 endpoint 走的是 ConfigMap（chart 有 checksum/config），那条路 helm 自己会滚。
        rollSecretConsumers(client, request.getTargetNamespace(), request.getTargetSecretName(),
                SecretConsumers.hashOf(Map.of(
                        TempoObjstoreObjects.ACCESS_KEY, credentials[0],
                        TempoObjstoreObjects.SECRET_KEY, credentials[1])));
    }

    /** 写入采集器的 ES 登录凭据，并通过 Collector 自定义资源触发必要的滚动更新。 */
    public void otelEsSecret(OtelEsSecretRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())
                || isBlank(request.getTargetNamespace()) || isBlank(request.getTargetSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "ES 凭证参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 按表单指定位置读取源 Secret，未找到时停止同步。
        Secret source = client.secrets().inNamespace(request.getNamespace())
                .withName(request.getSecretName()).get();
        if (source == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "凭证 Secret 不存在：" + request.getNamespace() + "/" + request.getSecretName());
        }
        // 来源 Secret 的 key 固定为 username / password（平台约定，表单只让选 Secret 名）
        String username = OtelEsSecretObjects.value(source, OtelEsSecretObjects.USERNAME_KEY);
        String password = OtelEsSecretObjects.value(source, OtelEsSecretObjects.PASSWORD_KEY);
        if (isBlank(username) || isBlank(password)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "凭证 Secret 必须包含 username / password 两个 key：" + request.getSecretName());
        }
        // 目标 Secret 只保留采集器实际使用的用户名和口令。
        Secret target = OtelEsSecretObjects.build(username, password,
                request.getTargetNamespace(), request.getTargetSecretName());
        // 先写入采集器使用的目标 Secret，成功后才能更新工作负载。
        client.secrets().inNamespace(request.getTargetNamespace())
                .resource(target)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        // collector 的 Pod 由 otel-operator 从 CR 生成：给那个 Deployment 打注解会被 reconcile 改回去，
        // 正确的手柄是 CR 的 spec.podAnnotations（collector 同样只在启动时读环境变量）。
        try {
            // 凭据内容变化时同步采集器配置，让后续滚动更新使用新凭据。
            if (SecretConsumers.alignCollector(client, request.getTargetNamespace(),
                    request.getCollectorName(), request.getTargetSecretName(),
                    SecretConsumers.hashOf(Map.of(
                            OtelEsSecretObjects.USERNAME_KEY, username,
                            OtelEsSecretObjects.PASSWORD_KEY, password)))) {
                log.info("ES 凭证变更，已让 otel-operator 滚动 collector（{}/{}）",
                        request.getTargetNamespace(), request.getCollectorName());
            }
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "ES 凭证 Secret 已更新，但滚动 collector 失败，请核对采集器是否已加载新凭证", e);
        }
    }

    /** 监控 CRD 未安装时跳过采集规则，返回值供平台展示。 */
    public boolean otelServiceMonitor(OtelServiceMonitorRequestDTO request) {
        if (isBlank(request.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少命名空间");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 集群未提供 ServiceMonitor 时跳过创建，允许先安装采集器。
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName("servicemonitors.monitoring.coreos.com").get() == null) {
            return false;
        }
        // 采集规则与本次安装的 collector 位于同一个命名空间。
        client.genericKubernetesResources(OtelServiceMonitorObjects.CRD)
                .inNamespace(request.getNamespace())
                .resource(OtelServiceMonitorObjects.build(request.getNamespace()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return true;
    }

    /** 关闭追踪时直接删除规则，开启时要求采样率有效且目标网关存在。 */
    public boolean otelTelemetry(OtelTelemetryRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getName())
                || isBlank(request.getGatewayName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Telemetry 参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 集群未提供 Telemetry 时无法写入或删除规则，按未配置返回。
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName("telemetries.telemetry.istio.io").get() == null) {
            return false;
        }
        if (!Boolean.TRUE.equals(request.getEnabled())) {
            // 删除不依赖目标 Gateway 仍然存在。
            client.genericKubernetesResources(OtelTelemetryObjects.CRD)
                    .inNamespace(request.getNamespace())
                    .withName(request.getName())
                    .delete();
            return true;
        }
        Integer sampling = request.getSamplingPercentage();
        if (sampling == null || sampling < 1 || sampling > 100) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "采样率必须在 1..100 之间");
        }
        // 仅在实际存在的网关上启用追踪，缺少目标时跳过。
        if (client.genericKubernetesResources(OtelTelemetryObjects.GATEWAY_CRD)
                .inNamespace(request.getNamespace())
                .withName(request.getGatewayName()).get() == null) {
            return false;
        }
        // 只为本次选定的网关配置随机采样。
        client.genericKubernetesResources(OtelTelemetryObjects.CRD)
                .inNamespace(request.getNamespace())
                .resource(OtelTelemetryObjects.build(request.getNamespace(), request.getName(),
                        request.getGatewayName(), sampling))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return true;
    }

    /** 查询已有追踪规则，区分规则缺失和规则存在但未设置采样率。 */
    public OtelTelemetryStateDTO otelTelemetryState(String clusterId, String namespace, String name) {
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        // 没有 Telemetry 资源类型时，编辑表单按未启用且无采样率回填。
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName("telemetries.telemetry.istio.io").get() == null) {
            return new OtelTelemetryStateDTO(false, null);
        }
        GenericKubernetesResource resource = client.genericKubernetesResources(OtelTelemetryObjects.CRD)
                .inNamespace(namespace).withName(name).get();
        if (resource == null) {
            return new OtelTelemetryStateDTO(false, null);
        }
        Integer sampling = null;
        // 回填首条 tracing 配置中的采样率，兼容未写该字段的历史对象。
        Object spec = resource.getAdditionalProperties().get("spec");
        if (spec instanceof Map<?, ?> m && m.get("tracing") instanceof List<?> list && !list.isEmpty()
                && list.get(0) instanceof Map<?, ?> tracing
                && tracing.get("randomSamplingPercentage") instanceof Number n) {
            sampling = n.intValue();
        }
        return new OtelTelemetryStateDTO(true, sampling);
    }
}
