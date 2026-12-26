package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.IstioHttpsRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import com.coding.k8sserver.components.IstioGatewayCertificate;
import com.coding.k8sserver.components.IstioMonitors;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static com.coding.k8sserver.components.install.InstallSecrets.isBlank;

/** 维护应用网关的 HTTPS 配置、对外监听和安装后的监控规则。 */
@Component("istio")
@RequiredArgsConstructor
public final class IstioLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    @Override
    public String afterInstall(String clusterId, ReleaseInstallSpecDTO release) {
        if (!"istio-gateway".equals(release.getChartCode())) {
            return null;
        }
        try {
            // 从网关侧发起时要求网关已就绪，监控联动异常仍由当前发布回报。
            return IstioMonitors.reconcile(clientFactory.getAdminClient(clusterId), true);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Helm 已安装，但 Istio 监控规则配置失败：" + e.getMessage(), e);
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

    /** 根据调用方式替换或合并监听，集群没有 Gateway API 时返回 false。 */
    public boolean externalGateway(ExternalGatewayRequestDTO request) {
        if (isBlank(request.getNamespace()) || isBlank(request.getName())
                || isBlank(request.getServiceName())
                || request.getListeners() == null || request.getListeners().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "external-gateway 参数不完整");
        }
        // 即使集群缺少 CRD，也先拒绝冲突的端口、域名及不合法的 TLS 配置。
        validateListeners(request.getListeners());
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 监听参数校验通过后才检查 Gateway API，未安装 CRD 时原样返回未应用。
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName(ExternalGatewayObjects.CRD_NAME).get() == null) {
            return false;
        }
        boolean merge = Boolean.TRUE.equals(request.getMerge());
        boolean platformGateway = "istio-system".equals(request.getNamespace())
                && "external-gateway".equals(request.getName());
        AppGatewayHttps.Settings https = request.getIstioHttps();
        if (https != null && (merge || !platformGateway)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "只有 Istio 组件可配置应用网关 HTTPS 证书");
        }
        // 将表单中的协议和证书引用转换为 Gateway API 监听规格。
        List<Map<String, Object>> specs = ExternalGatewayObjects.listenerSpecs(request.getListeners());
        Map<String, String> allowedLabels = request.getAllowedListenerLabels();
        if (merge || platformGateway) {
            // 合并监听或更新平台网关时读取已有配置，用于保留其他组件的监听。
            GenericKubernetesResource existing = client.genericKubernetesResources(ExternalGatewayObjects.CRD)
                    .inNamespace(request.getNamespace()).withName(request.getName()).get();
            // 按覆盖或合并规则保留其他组件已写入的监听。
            specs = ExternalGatewayObjects.reconcileListeners(existing, specs, merge);
            // Harbor 合并监听时不改变 Istio 维护的域名、证书和端口池授权。
            if (merge && platformGateway) {
                https = ExternalGatewayObjects.configuredHttps(existing);
            }
            if (merge && (allowedLabels == null || allowedLabels.isEmpty())) {
                // 合并请求没有指定授权标签时，继承已有的 ListenerSet 准入范围。
                allowedLabels = ExternalGatewayObjects.allowedListenerLabelsOf(existing);
            }
        }
        // 将 Gateway 绑定到指定的入口 Service，再写入应用网关 HTTPS 配置。
        GenericKubernetesResource gateway = ExternalGatewayObjects.buildWithSpecs(
                request.getNamespace(), request.getName(),
                request.getServiceName(), specs, allowedLabels);
        // 应用网关的 HTTPS 设置随 Gateway 一起保存，供后续合并时读取。
        ExternalGatewayObjects.setApplicationHttps(gateway, https);
        // 以统一的字段管理者提交合并结果，绑定的入口服务由前面的请求参数确定。
        client.genericKubernetesResources(ExternalGatewayObjects.CRD)
                .inNamespace(request.getNamespace())
                .resource(gateway)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return true;
    }

    /** 检查名称及端口与域名组合的唯一性，按监听协议补齐或清空 TLS 设置。 */
    private static void validateListeners(List<GatewayListenerDTO> listeners) {
        Set<String> names = new HashSet<>();
        Set<String> portHosts = new HashSet<>();
        for (GatewayListenerDTO listener : listeners) {
            if (isBlank(listener.getName()) || !names.add(listener.getName())
                    || listener.getPort() == null || listener.getPort() < 1 || listener.getPort() > 65535) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "Gateway listener 名称/端口不合法：" + listener.getName());
            }
            // Gateway API 要求 (port, hostname) 唯一：同一端口上放多条 listener 必须各写 hostname
            String host = listener.getHostname() == null ? "" : listener.getHostname().trim().toLowerCase();
            if (!portHosts.add(listener.getPort() + "|" + host)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "同一端口上的 listener 必须用不同的 hostname：port=" + listener.getPort()
                                + " host=" + (host.isEmpty() ? "(空)" : host));
            }
            String protocol = listener.getProtocol() == null ? ""
                    : listener.getProtocol().toUpperCase(Locale.ROOT);
            if (!ExternalGatewayObjects.PROTOCOLS.contains(protocol)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "不支持的监听协议：" + listener.getProtocol());
            }
            listener.setProtocol(protocol);
            boolean tlsProtocol = "HTTPS".equals(protocol) || "TLS".equals(protocol);
            // 非 TLS 协议直接清空证书与终止模式，避免遗留上一次编辑的配置。
            if (!tlsProtocol) {
                listener.setTlsMode(null);
                listener.setTlsSecret(null);
                continue;
            }
            // 未显式指定时 HTTPS 默认终止，TLS 默认透传。
            String mode = listener.getTlsMode() == null || listener.getTlsMode().isBlank()
                    ? ("HTTPS".equals(protocol) ? "Terminate" : "Passthrough")
                    : listener.getTlsMode();
            if (!"Terminate".equals(mode) && !"Passthrough".equals(mode)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "不支持的 TLS 模式：" + listener.getTlsMode());
            }
            if ("HTTPS".equals(protocol) && "Passthrough".equals(mode)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "HTTPS listener 只能是 Terminate：" + listener.getName());
            }
            if ("Terminate".equals(mode) && isBlank(listener.getTlsSecret())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "TLS Terminate 必须指定证书 Secret：" + listener.getName());
            }
            listener.setTlsMode(mode);
        }
    }
}
