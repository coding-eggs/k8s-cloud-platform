package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.IstioHttpsRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.IstioGatewayCertificate;
import com.coding.k8sserver.components.IstioMonitors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 维护应用网关的 HTTPS 配置、对外监听和安装后的监控规则。 */
@Component("istio")
@RequiredArgsConstructor
public final class IstioLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    @Override
    public void preflight(ComponentInstallRequestDTO request) {
        // 入口 Service 还未变更，必须用即将发布的端口表检查已有 Harbor 监听。
        ExternalGatewayReconciler.preflight(clientFactory, request, false);
    }

    @Override
    public String afterInstall(String clusterId, ReleaseInstallSpecDTO release) {
        if (!"istio-gateway".equals(release.getChartCode())) {
            return null;
        }
        try {
            // 从网关侧发起时要求网关已就绪，监控联动异常仍由当前发布回报。
            return IstioMonitors.reconcile(clientFactory.getAdminClient(clusterId), true);
        } catch (RuntimeException e) {
            // Helm 已完成。只追加监控规则自身的业务校验原因，不暴露集群异常原文。
            String reason = FailureDiagnostics.businessMessage(e, "请核对监控 CRD 和集群连接");
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "Helm 已安装，但 Istio 监控规则配置失败：" + reason, e);
        }
    }

    /** 校验已有证书或在安装网关前导入本次提交的证书。 */
    public void istioHttps(IstioHttpsRequestDTO request) {
        if (request.getSettings() == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少 Istio 应用网关 HTTPS 证书配置");
        }
        // 私钥只用于本次证书操作，不进入 Helm 参数。
        IstioGatewayCertificate.configure(clientFactory.getAdminClient(request.getClusterId()),
                request.getSettings(), request.getTlsCert(), request.getTlsKey());
    }

    /** Istio 覆盖端口表，Harbor 只维护保留监听。集群尚无 CRD 时，清理无需执行，写入返回 false。 */
    public boolean externalGateway(ExternalGatewayRequestDTO request) {
        return ExternalGatewayReconciler.apply(clientFactory, request);
    }
}
