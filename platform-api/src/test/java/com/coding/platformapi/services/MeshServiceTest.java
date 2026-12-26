package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.k8s.dto.MeshStatusDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sMeshClient;
import com.coding.platformapi.models.ComponentStatusDTO;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * mesh-status 的组装口径（S1.2 收口后：四个字段全部来自组件清单 + capability 列的 versions）。
 *
 * <p>收口前的三层来源（ztunnel 活探 + 两组 capability 各判一次）已合并成一份派生实现
 * （{@link ClusterComponentService}）。本测试钉住三件事：
 * <ol>
 *   <li>Istio 安装状态与 Ambient 可用性分别判断，部分就绪可用，关键服务无就绪副本时阻断；</li>
 *   <li>{@code gatewayApiVersions} 仍来自 capability 列（组件清单不回答"哪些版本"）；</li>
 *   <li>未探测（全部 UNKNOWN）→ 全 false，<b>不抛</b> —— "不知道"不是"没装"，但 DTO 只有布尔，
 *       全 false 与既有"未探测"渲染一致。</li>
 * </ol>
 */
class MeshServiceTest {

    private final K8sClusterMapper clusterMapper = mock(K8sClusterMapper.class);
    private final ClusterComponentService componentService = mock(ClusterComponentService.class);
    private final ClusterCapabilityService capabilityService =
            new ClusterCapabilityService(clusterMapper, JsonMapper.builder().build());
    private final K8sMeshClient mesh = mock(K8sMeshClient.class);
    private final AuthContext auth = mock(AuthContext.class);
    private final MeshService svc = new MeshService(mesh, componentService, capabilityService,
            mock(ComponentInstallService.class), mock(K8sComponentClient.class),
            new GatewayFeatureGuard(new ComponentFeatureGuard(componentService), capabilityService, mesh,
                    mock(K8sClient.class)), auth, mock(PlatformTenantMapper.class));

    @Test
    void gatewayClassReadsReportMissingApiBeforeKubernetesLookup() {
        when(auth.isPlatformSide()).thenReturn(true);
        GatewayClassDTO query = new GatewayClassDTO();
        query.setClusterId("c1");
        for (String snapshot : new String[]{null, "{\"networking.istio.io\":[\"v1\"]}", "{\"gateway.networking.k8s.io\":[]}"}) {
            stubCapability(snapshot);
            for (Runnable action : List.<Runnable>of(() -> svc.listGatewayClasses(query),
                    () -> svc.gatewayClassRefs("c1"), () -> svc.getGatewayClass("c1", "demo"),
                    () -> svc.gatewayClassYaml("c1", "demo"))) {
                assertThatThrownBy(action::run).isInstanceOfSatisfying(CloudPlatformException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(EnumResponseType.OPERATION_NOT_SUPPORTED.getCode());
                    assertThat(e.getMessage()).contains("未探测到 Gateway API", "刷新能力");
                });
            }
        }
        verifyNoInteractions(mesh, componentService);
    }

    @Test
    void gatewayClassReadsWorkWithoutIstioAndReportActualLookupFailures() {
        when(auth.isPlatformSide()).thenReturn(true);
        stubCapability("{\"gateway.networking.k8s.io\":[\"v1\"]}");
        GatewayClassDTO query = new GatewayClassDTO();
        query.setClusterId("c1");
        GatewayClassDTO external = new GatewayClassDTO();
        external.setName("demo");
        external.setControllerName("acme.example/gateway");
        when(mesh.listGatewayClasses(query)).thenReturn(List.of(external));
        when(mesh.gatewayClassRefs("c1")).thenReturn(List.of(external));
        when(mesh.getGatewayClass("c1", "demo")).thenReturn(external);
        when(mesh.gatewayClassYaml("c1", "demo")).thenReturn("kind: GatewayClass");
        assertThat(svc.listGatewayClasses(query)).containsExactly(external);
        assertThat(svc.gatewayClassRefs("c1")).containsExactly(external);
        assertThat(svc.getGatewayClass("c1", "demo")).isSameAs(external);
        assertThat(svc.gatewayClassYaml("c1", "demo")).isEqualTo("kind: GatewayClass");
        when(mesh.listGatewayClasses(query)).thenThrow(new IllegalStateException("connection failed"));
        assertThatThrownBy(() -> svc.listGatewayClasses(query)).hasMessage("connection failed");
        verifyNoInteractions(componentService);
    }

    @Test
    void meshStatus_derives_from_the_component_states() {
        stubCapability("{\"gateway.networking.k8s.io\":[\"v1\",\"v1beta1\"],\"networking.istio.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.HEALTHY)));

        MeshStatusDTO dto = svc.meshStatus("c1");

        assertThat(dto.isHasIstio()).isTrue();
        // Gateway API 并入 istio 后不再有独立组件行：CRD 是否可用直接看 capability 的 group 版本
        assertThat(dto.isHasGatewayApi()).isTrue();
        // ambient 跟着 istio 走（同一个安装单元，2026-10-18 合并）
        assertThat(dto.isIstioAmbient()).isTrue();
        assertThat(dto.getGatewayApiVersions()).containsExactly("v1", "v1beta1");
    }

    @Test
    void gatewayApiIsAnsweredByTheCapabilitySnapshotNotByIstioState() {
        // istiod 探测不到（UNKNOWN）不影响 Gateway API 自己的判定：CRD 在就是可用
        stubCapability("{\"networking.istio.io\":[\"v1\"],\"gateway.networking.k8s.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.UNKNOWN)));

        MeshStatusDTO dto = svc.meshStatus("c1");

        assertThat(dto.isIstioAmbient()).isFalse();
        assertThat(dto.isHasIstio()).isTrue();
        assertThat(dto.isHasGatewayApi()).isTrue();
    }

    @Test
    void missingDataPlaneBlocksAmbientEvenWhenIstiodIsHealthy() {
        stubCapability(null);
        ComponentStatusDTO istio = status("istio", ClusterComponentService.HEALTHY);
        istio.setFeatureBlocks(Map.of("ambient-mesh", "缺少 ztunnel"));
        when(componentService.status("c1")).thenReturn(List.of(istio));

        MeshStatusDTO dto = svc.meshStatus("c1");
        assertThat(dto.isHasIstio()).isTrue();
        assertThat(dto.isIstioAmbient()).isFalse();
    }

    @Test
    void noGatewayGroupMeansNoGatewayApi() {
        stubCapability("{\"networking.istio.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.HEALTHY)));

        MeshStatusDTO dto = svc.meshStatus("c1");

        assertThat(dto.isHasGatewayApi()).isFalse();
        assertThat(dto.getGatewayApiVersions()).isEmpty();
    }

    @Test
    void allUnknownMeansNotProbedNotAbsent() {
        // 集群探测不到（或尚未探测）→ 全 false；与既有「未探测」的渲染一致，不抛
        stubCapability(null);
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.UNKNOWN)));

        MeshStatusDTO dto = svc.meshStatus("c1");

        assertThat(dto.isHasGatewayApi()).isFalse();
        assertThat(dto.getGatewayApiVersions()).isEmpty();   // 空列表而不是 null
        assertThat(dto.isHasIstio()).isFalse();
        assertThat(dto.isIstioAmbient()).isFalse();
    }

    @Test
    void aNotInstalledIstioIsNotAmbient() {
        stubCapability("{\"gateway.networking.k8s.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.NOT_INSTALLED)));

        assertThat(svc.meshStatus("c1").isIstioAmbient()).isFalse();
    }

    @Test
    void unknownComponentsFallBackToTheCapabilitySnapshot() {
        // ⭐ 评审修正：集群不可达 → 组件 UNKNOWN。此时**不能**说"没装"（本仓修过的坑），
        //    退回 DB 快照（capability 列非空即装过）
        stubCapability("{\"gateway.networking.k8s.io\":[\"v1\"],\"networking.istio.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.UNKNOWN)));

        MeshStatusDTO dto = svc.meshStatus("c1");

        assertThat(dto.isHasIstio()).isTrue();
        assertThat(dto.isHasGatewayApi()).isTrue();
        assertThat(dto.isIstioAmbient()).isFalse(); // 快照不回答 ztunnel
    }

    @Test
    void aConfirmedMissingIstioStaysFalse() {
        // 探测**成功了**且没命中（NOT_INSTALLED）时，快照虽还留着 group 也要判 false ——
        // 那是"CRD 在、istiod 没了"，不是"不知道"
        stubCapability("{\"networking.istio.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of(
                status("istio", ClusterComponentService.NOT_INSTALLED)));

        assertThat(svc.meshStatus("c1").isHasIstio()).isFalse();
    }

    @Test
    void aMissingComponentRowIsTreatedAsAbsent() {
        // 组件清单里没有这一条（理论上不会发生）→ 按不可用处理，别 NPE
        stubCapability("{\"gateway.networking.k8s.io\":[\"v1\"]}");
        when(componentService.status("c1")).thenReturn(List.of());

        MeshStatusDTO dto = svc.meshStatus("c1");

        assertThat(dto.isHasGatewayApi()).isTrue();
        assertThat(dto.isHasIstio()).isFalse();
        assertThat(dto.isIstioAmbient()).isFalse();
    }

    @Test
    void ambientRemainsAvailableWithPartialControlPlaneAndNodeCoverage() {
        stubCapability(null);
        ComponentStatusDTO istio = status("istio", ClusterComponentService.UNHEALTHY);
        istio.setReady(1);
        istio.setDesired(2);
        istio.setFeatureWarning("Istio 部分就绪（1/2）");
        istio.setFeatureWarnings(Map.of("ambient-mesh", "Istio ztunnel 部分就绪（3/4）"));
        istio.setFeatureBlocks(Map.of("harbor-route", "缺少 external-gateway"));
        when(componentService.status("c1")).thenReturn(List.of(istio));

        MeshStatusDTO dto = svc.meshStatus("c1");
        assertThat(dto.isHasIstio()).isTrue();
        assertThat(dto.isIstioAmbient()).isTrue();

        istio.setFeatureBlocks(Map.of("ambient-mesh", "Istio CNI 未就绪"));
        assertThat(svc.meshStatus("c1").isIstioAmbient()).isFalse();
    }

    @Test
    void istioWithZeroReadyReplicasIsInstalledButCannotServeAmbient() {
        ComponentStatusDTO istio = status("istio", ClusterComponentService.UNHEALTHY);
        istio.setReady(0);
        istio.setDesired(2);
        when(componentService.status("c1")).thenReturn(List.of(istio));

        MeshStatusDTO dto = svc.meshStatus("c1");
        assertThat(dto.isHasIstio()).isTrue();
        assertThat(dto.isIstioAmbient()).isFalse();
    }

    @Test
    void unknownReplicaCountsDoNotAllowAmbientOnUnhealthyIstio() {
        when(componentService.status("c1")).thenReturn(List.of(status("istio", ClusterComponentService.UNHEALTHY)));
        MeshStatusDTO status = svc.meshStatus("c1");
        assertThat(status.isHasIstio()).isTrue();
        assertThat(status.isIstioAmbient()).isFalse();
    }

    private static ComponentStatusDTO status(String code, String state) {
        ComponentStatusDTO s = new ComponentStatusDTO();
        s.setCode(code);
        s.setState(state);
        return s;
    }

    private void stubCapability(String capabilityJson) {
        K8sCluster c = new K8sCluster();
        c.setClusterId("c1");
        c.setCapability(capabilityJson);
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(c);
    }
}
