package com.coding.platformapi.registry;

import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.K8sProvisioningService;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 「Harbor 装在哪些集群、地址是什么」只有这一个真相源。 */
class HarborInstallLocatorTest {

    PlatformComponentOperationMapper operations = mock(PlatformComponentOperationMapper.class);
    K8sProvisioningService provisioning = mock(K8sProvisioningService.class);
    private final ClusterComponentService components =
            mock(ClusterComponentService.class);
    HarborInstallLocator locator = new HarborInstallLocator(operations, provisioning, components);

    private static K8sCluster cluster(String id, String name) {
        K8sCluster c = new K8sCluster();
        c.setClusterId(id);
        c.setClusterName(name);
        return c;
    }

    private static PlatformComponentOperation op(String snapshot) {
        PlatformComponentOperation o = new PlatformComponentOperation();
        o.setValuesSnapshot(snapshot);
        return o;
    }

    @Test
    void removedRegistryIsNotActiveEvenWhenTheLastRecordContainsItsAddress() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        PlatformComponentOperation removed = op("{\"__platform\":{\"harbor\":{\"host\":\"harbor.test\"}}}");
        removed.setAction("UNINSTALL");
        when(operations.selectLatestSuccess("c1", "harbor")).thenReturn(removed);

        assertThat(locator.all()).isEmpty();
        assertThat(locator.currentAccess("c1")).isNull();
        // 历史地址仍可定位待清理资源。
        assertThat(locator.access("c1").host()).isEqualTo("harbor.test");
    }

    @Test
    void managedHostsRequireLiveHealthAndExternalRegistriesStayAvailable() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        when(operations.selectLatestSuccess("c1", "harbor"))
                .thenReturn(op("{\"__platform\":{\"harbor\":{\"host\":\"harbor.test\",\"https\":true}}}"));
        when(components.localRegistryFlag("c1")).thenReturn(
                new ComponentFlagDTO(false, "Harbor 未就绪", List.of("Harbor")));
        assertThat(locator.endpointIssue("https://Harbor.test:443/demo", false)).isEqualTo("Harbor 未就绪");
        assertThat(locator.endpointIssue("external.test", false)).isNull();
        assertThat(locator.endpointIssue("lost.test", true)).contains("安装记录");
    }

    @Test
    void degradedGateOnlyAppliesToTheMatchedAuthorityAndReadsItsFlagOnce() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        when(operations.selectLatestSuccess("c1", "harbor"))
                .thenReturn(op("{\"__platform\":{\"harbor\":{\"host\":\"harbor.test\"}}}"));
        when(components.localRegistryFlag("c1")).thenReturn(
                new ComponentFlagDTO(true, null, List.of(), "Harbor 部分就绪"));
        assertThat(locator.endpointGate("https://HARBOR.test:443/robot", true))
                .isEqualTo(new HarborInstallLocator.Gate(null, "Harbor 部分就绪"));
        assertThat(locator.endpointGate("harbor.test:8443", false)).isEqualTo(HarborInstallLocator.Gate.CLEAR);
        assertThat(locator.endpointGate("external.test", false)).isEqualTo(HarborInstallLocator.Gate.CLEAR);
        assertThat(locator.endpointGate("gone.test", true)).isEqualTo(HarborInstallLocator.Gate.MISSING);
        verify(components).localRegistryFlag("c1");
    }

    @Test
    void unavailableOrUnknownRegistryNeverReturnsADegradedWarning() {
        when(components.localRegistryFlag("c1")).thenReturn(
                new ComponentFlagDTO(false, "Harbor 未就绪", List.of("Harbor"), "过时提示"));
        assertThat(locator.gate("c1")).isEqualTo(new HarborInstallLocator.Gate("Harbor 未就绪", null));
        assertThat(locator.gate("unknown").issue()).contains("重新探测");
        assertThat(locator.gate("unknown").warning()).isNull();
    }

    @Test
    void listsOnlyClustersWithASuccessfulHarborInstall() {
        when(provisioning.enabledClusters())
                .thenReturn(List.of(cluster("c1", "主集群"), cluster("c2", "业务集群")));
        when(operations.selectLatestSuccess("c1", "harbor"))
                .thenReturn(op("{\"__platform\":{\"harbor\":"
                        + "{\"host\":\"harbor.ackcp.cloud\",\"https\":true,\"exposeMode\":\"route\"}}}"));
        when(operations.selectLatestSuccess("c2", "harbor")).thenReturn(null);

        List<HarborInstallLocator.InstalledHarbor> all = locator.all();

        assertThat(all).hasSize(1);
        assertThat(all.get(0).clusterId()).isEqualTo("c1");
        assertThat(all.get(0).clusterName()).isEqualTo("主集群");
        assertThat(all.get(0).access().host()).isEqualTo("harbor.ackcp.cloud");
        assertThat(all.get(0).access().https()).isTrue();
        assertThat(all.get(0).access().baseUrl()).isEqualTo("https://harbor.ackcp.cloud");
        assertThat(all.get(0).exposeMode()).isEqualTo("route");
    }

    @Test
    void fallsBackToHostWhenExternalHostIsMissing() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        when(operations.selectLatestSuccess("c1", "harbor"))
                .thenReturn(op("{\"__platform\":{\"harbor\":{\"host\":\"192.168.31.80:30002\"}}}"));

        assertThat(locator.all().get(0).access().host()).isEqualTo("192.168.31.80:30002");
        assertThat(locator.all().get(0).access().https()).isFalse();
    }

    @Test
    void unparsableSnapshotIsTreatedAsNotInstalled() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        when(operations.selectLatestSuccess("c1", "harbor")).thenReturn(op("not json"));

        assertThat(locator.all()).isEmpty();
        assertThat(locator.access("c1")).isNull();
    }

    @Test
    void isPlatformHostIgnoresSchemePathAndCase() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        when(operations.selectLatestSuccess("c1", "harbor"))
                .thenReturn(op("{\"__platform\":{\"harbor\":{\"host\":\"harbor.ackcp.cloud\"}}}"));

        assertThat(locator.isPlatformHost("https://harbor.ackcp.cloud/v2/")).isTrue();
        assertThat(locator.isPlatformHost("HARBOR.ACKCP.CLOUD")).isTrue();
        assertThat(locator.isPlatformHost("harbor.other.corp")).isFalse();
        assertThat(locator.isPlatformHost(null)).isFalse();
    }

    @Test
    void isPlatformHostTreatsDefaultPortsAsTheSameHost() {
        when(provisioning.enabledClusters()).thenReturn(List.of(cluster("c1", "主集群")));
        when(operations.selectLatestSuccess("c1", "harbor"))
                .thenReturn(op("{\"__platform\":{\"harbor\":{\"host\":\"harbor.ackcp.cloud\",\"https\":true}}}"));

        // route 暴露时安装记录里不带端口；用户填 :443 其实还是同一台，不能放行成"外部连接"
        assertThat(locator.isPlatformHost("https://harbor.ackcp.cloud:443")).isTrue();
        // 非默认端口是另一回事，照旧不算同一台
        assertThat(locator.isPlatformHost("harbor.ackcp.cloud:8443")).isFalse();
    }

    @Test
    void hostOfStripsSchemeAndPath() {
        assertThat(HarborInstallLocator.hostOf("https://harbor.x:8443/a/b")).isEqualTo("harbor.x:8443");
        assertThat(HarborInstallLocator.hostOf("harbor.x")).isEqualTo("harbor.x");
        assertThat(HarborInstallLocator.hostOf(null)).isEmpty();
    }
}
