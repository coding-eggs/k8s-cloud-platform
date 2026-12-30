package com.coding.platformapi.k8s;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.IstioHttpsRequestDTO;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 跨文件接口：platform-api 发给 k8s-server 的安装请求必须带 componentCode 与 action ——
 * k8s-server 用 componentCode 拼 release 标签，漏了会在 release secret 上留下 component=null。
 */
class K8sComponentClientTest {

    @Test
    void onlyTheDedicatedHttpsEndpointReceivesThePem() {
        K8sServerGateway gateway = mock(K8sServerGateway.class);
        K8sComponentClient client = new K8sComponentClient(gateway);
        client.applyIstioHttps("c1", AppGatewayHttps.DEFAULTS, "cert-pem", "key-pem");
        client.ensureExternalGateway("c1", "istio-system", "external-gateway", "external-gateway",
                List.of(), null, AppGatewayHttps.DEFAULTS);

        ArgumentCaptor<IstioHttpsRequestDTO> input = ArgumentCaptor.forClass(IstioHttpsRequestDTO.class);
        verify(gateway).exchange(eq(HttpMethod.POST), eq("/components/istio-https"),
                isNull(), input.capture(), any());
        IstioHttpsRequestDTO value = input.getValue();
        assertThat(value.getClusterId()).isEqualTo("c1");
        assertThat(value.getSettings()).isEqualTo(AppGatewayHttps.DEFAULTS);
        assertThat(value.getTlsCert()).isEqualTo("cert-pem");
        assertThat(value.getTlsKey()).isEqualTo("key-pem");
        assertThat(value.toString()).doesNotContain("cert-pem", "key-pem");

        ArgumentCaptor<ExternalGatewayRequestDTO> external = ArgumentCaptor.forClass(ExternalGatewayRequestDTO.class);
        verify(gateway).exchange(eq(HttpMethod.POST), eq("/components/external-gateway"),
                isNull(), external.capture(), any());
        assertThat(external.getValue().getIstioHttps()).isEqualTo(AppGatewayHttps.DEFAULTS);
        assertThat(external.getValue().getClearManagedListeners()).isNotEqualTo(true);
        assertThat(external.getValue().toString()).doesNotContain("cert-pem", "key-pem");
    }

    /** 普通下发参数缺失或空表都不能隐式变成清理请求。 */
    @Test
    void ensureNeverDelegatesAnImplicitDelete() {
        K8sServerGateway gateway = mock(K8sServerGateway.class);
        K8sComponentClient client = new K8sComponentClient(gateway);
        client.ensureExternalGateway("c1", "istio-system", "external-gateway", "external-gateway", List.of(), true);
        client.ensureExternalGateway("c1", "istio-system", "external-gateway", "external-gateway", List.of(), false);
        client.ensureExternalGateway("c1", "istio-system", "external-gateway", "external-gateway", null, false);
        ArgumentCaptor<ExternalGatewayRequestDTO> requests = ArgumentCaptor.forClass(ExternalGatewayRequestDTO.class);
        verify(gateway, times(3)).exchange(eq(HttpMethod.POST), eq("/components/external-gateway"),
                isNull(), requests.capture(), any());
        assertThat(requests.getAllValues()).allSatisfy(r -> assertThat(r.getClearManagedListeners()).isNull());
    }

    /** 清理入口限定到平台网关，不能通过参数指定任意组件或命名空间。 */
    @Test
    void cleanupIdentifiesTheComponentAndAlwaysTargetsThePlatformGateway() {
        K8sServerGateway gateway = mock(K8sServerGateway.class);
        K8sComponentClient client = new K8sComponentClient(gateway);
        assertThatThrownBy(() -> client.clearExternalGatewayListeners("c1", "other"))
                .isInstanceOf(IllegalArgumentException.class);
        client.clearExternalGatewayListeners("c1", "harbor");
        client.clearExternalGatewayListeners("c1", "istio");
        ArgumentCaptor<ExternalGatewayRequestDTO> requests = ArgumentCaptor.forClass(ExternalGatewayRequestDTO.class);
        verify(gateway, times(2)).exchange(eq(HttpMethod.POST), eq("/components/external-gateway"),
                isNull(), requests.capture(), any());
        assertThat(requests.getAllValues()).extracting(ExternalGatewayRequestDTO::getMerge)
                .containsExactly(true, false);
        assertThat(requests.getAllValues()).allSatisfy(request -> {
            assertThat(request.getNamespace()).isEqualTo("istio-system");
            assertThat(request.getName()).isEqualTo("external-gateway");
            assertThat(request.getServiceName()).isEqualTo("external-gateway");
            assertThat(request.getListeners()).isEmpty();
            assertThat(request.getClearManagedListeners()).isTrue();
        });
    }

    @Test
    void calicoHostEndpointUsesTheCurrentClustersReadEndpoint() {
        K8sServerGateway gateway = mock(K8sServerGateway.class);
        new K8sComponentClient(gateway).calicoHostEndpoint("c1");
        verify(gateway).exchange(eq(HttpMethod.GET), eq("/components/calico-host-endpoint"),
                eq(Map.of("clusterId", "c1")), isNull(), any());
    }

    @Test
    void uninstallPreviewUsesTheReadOnlyEndpointWithAnExplicitAction() {
        K8sServerGateway gateway = mock(K8sServerGateway.class);
        new K8sComponentClient(gateway).uninstallPreflight("c1", "longhorn", List.of());
        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(gateway).exchange(eq(HttpMethod.POST), eq("/components/uninstall/preflight"),
                isNull(), body.capture(), any());
        ComponentInstallRequestDTO req = (ComponentInstallRequestDTO) body.getValue();
        assertThat(req.getClusterId()).isEqualTo("c1");
        assertThat(req.getComponentCode()).isEqualTo("longhorn");
        assertThat(req.getAction()).isEqualTo("UNINSTALL");
    }

    @Test
    void itSendsTheComponentCodeAndAction() {
        K8sServerGateway gateway = mock(K8sServerGateway.class);

        new K8sComponentClient(gateway).applyComponent("c1", "metrics-server", "INSTALL", List.of());

        ArgumentCaptor<Object> body = ArgumentCaptor.forClass(Object.class);
        verify(gateway).exchangeSlow(eq(HttpMethod.POST), eq("/components/apply"),
                isNull(), body.capture(), any());
        ComponentInstallRequestDTO req = (ComponentInstallRequestDTO) body.getValue();
        assertThat(req.getClusterId()).isEqualTo("c1");
        assertThat(req.getComponentCode()).isEqualTo("metrics-server");
        assertThat(req.getAction()).isEqualTo("INSTALL");
    }
}
