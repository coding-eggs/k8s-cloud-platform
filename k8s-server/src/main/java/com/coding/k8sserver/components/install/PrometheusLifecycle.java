package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.PlatformAlertingRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.common.models.k8s.dto.ThanosObjstoreRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8sserver.components.IstioMonitors;
import com.coding.k8sserver.components.PlatformAlertingObjects;
import com.coding.k8sserver.components.SecretConsumers;
import com.coding.k8sserver.components.ThanosObjstoreObjects;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.List;

import static com.coding.k8sserver.components.install.InstallSecrets.isBlank;
import static com.coding.k8sserver.components.install.InstallSecrets.rollSecretConsumers;

/** 管理告警联动、Thanos 存储配置及网关采集规则，兼容先安装网格再安装监控的顺序。 */
@Component("prometheus-operator")
@RequiredArgsConstructor
public final class PrometheusLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    @Override
    public List<ComponentUninstallTarget> uninstallTargets() {
        return List.of(ComponentReleases.PROMETHEUS);
    }

    @Override
    public ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        // 管理集群带共享 Thanos，不允许通过只传入监控发布绕过画像限制。
        return new ConditionalUninstall(clientFactory, request, target, "kube-prometheus-stack", true,
                resources -> PrometheusUninstall.check(resources, request.getClusterId()));
    }

    @Override
    public String afterInstall(String clusterId, ReleaseInstallSpecDTO release) {
        // 管理集群同批下发的 Thanos 不重复触发网关监控联动。
        if (!"prometheus-operator".equals(release.getChartCode())) {
            return null;
        }
        try {
            // 从监控侧发起时允许网关尚未安装。已有平台网关时检查采集规则及其 CRD。
            return IstioMonitors.reconcile(clientFactory.getAdminClient(clusterId), false);
        } catch (RuntimeException e) {
            // Helm 已完成。只追加监控规则自身的业务校验原因，不暴露集群异常原文。
            String reason = FailureDiagnostics.businessMessage(e, "请核对监控 CRD 和集群连接");
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "Helm 已安装，但 Istio 监控规则配置失败：" + reason, e);
        }
    }

    /** 先写入回调密钥，再由 AlertmanagerConfig 引用该密钥。 */
    public void platformAlerting(PlatformAlertingRequestDTO request) {
        if (request.getNamespace() == null || request.getNamespace().isBlank()
                || request.getWebhookUrl() == null || request.getWebhookUrl().isBlank()
                || request.getToken() == null || request.getToken().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "平台告警联动参数不完整");
        }
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 仅在目标命名空间写入约定的 Secret，避免令牌进入 Helm 参数。
        client.secrets().inNamespace(request.getNamespace())
                .resource(PlatformAlertingObjects.secret(request.getNamespace(), request.getToken()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        // 使用相同的命名空间和固定对象名，重复安装时更新已有路由。
        client.genericKubernetesResources(PlatformAlertingObjects.ALERTMANAGER_CONFIG_CRD)
                .inNamespace(request.getNamespace())
                .resource(PlatformAlertingObjects.alertmanagerConfig(
                        request.getNamespace(), request.getWebhookUrl()))
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
    }

    /** 仅在集群内把源凭据转换为 Thanos 挂载的对象存储配置。 */
    public void thanosObjstore(ThanosObjstoreRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getSecretName())
                || isBlank(request.getEndpoint()) || isBlank(request.getBucket())
                || isBlank(request.getTargetNamespace()) || isBlank(request.getTargetSecretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Thanos 对象存储参数不完整");
        }
        // 源凭据和目标配置可以分属不同命名空间，两者都在本次指定的集群内处理。
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 定位源凭据后生成目标配置，保留本次安装传入的 TLS 验证选项。
        String[] credentials = InstallSecrets.credentials(client, request.getNamespace(), request.getSecretName());
        // 将端点、桶名和解码后的凭据转换为 Thanos 读取的 objstore 配置。
        String objstore = ThanosObjstoreObjects.objstoreYaml(request.getEndpoint(), request.getBucket(),
                credentials[0], credentials[1], request.isInsecureSkipVerify());

        Secret target = new SecretBuilder()
                .withNewMetadata()
                .withName(request.getTargetSecretName())
                .withNamespace(request.getTargetNamespace())
                .addToLabels("platform.coding/managed", "true")
                .addToLabels("platform.coding/component", "prometheus-operator")
                .endMetadata()
                .withType("Opaque")
                .addToStringData(ThanosObjstoreObjects.OBJSTORE_KEY, objstore)
                .build();
        // 先更新组件使用的目标 Secret，再按内容摘要触发必要的滚动更新。
        client.secrets().inNamespace(request.getTargetNamespace())
                .resource(target)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();

        // 改了 S3 地址 / 桶 / 凭证 → 消费方（compactor / receive / storegateway）必须重启：
        // 它们只在启动时读 --objstore.config-file，而 chart 的 checksum 注解算的是
        // global.objstore.config（平台没设，恒为默认值），helm upgrade 因此不会滚动 Pod。
        // 2026-10-26 用户实报：改完地址 helm 成功、Pod 没动，compactor/receive 继续往旧桶写。
        rollSecretConsumers(client, request.getTargetNamespace(), request.getTargetSecretName(),
                SecretConsumers.hashOf(objstore));
    }
}
