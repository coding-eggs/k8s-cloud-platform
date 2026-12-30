package com.coding.k8score.factory;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.k8s.K8sCluster;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证集群连接版本变化后各副本的客户端更新行为。 */
class ClusterClientRevisionTest {
    private final K8sClusterMapper store = mock(K8sClusterMapper.class);

    private KubernetesClientFactory replica() {
        KubernetesClientFactory factory = spy(new KubernetesClientFactory());
        ReflectionTestUtils.setField(factory, "k8sClusterMapper", store);
        doAnswer(invocation -> mock(KubernetesClient.class)).when(factory).createAdminClient(any());
        PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("t");
        tenant.setServiceAccount("tenant");
        tenant.setStatus((byte) 1);
        when(tenants.selectByPrimaryKey(any())).thenReturn(tenant);
        ReflectionTestUtils.setField(factory, "tenantMapper", tenants);
        doAnswer(invocation -> {
            Map<String, Instant> expiry = invocation.getArgument(3);
            expiry.put("t", Instant.MAX);
            return mock(KubernetesClient.class);
        }).when(factory).createTenantClient(any(), any(), any(), any());
        return factory;
    }

    private K8sCluster register(long revision, boolean enabled) {
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterId("c");
        cluster.setConnectionRevision(revision);
        cluster.setEnabled(enabled ? 1 : 0);
        when(store.selectConnectionState("c")).thenReturn(cluster);
        when(store.selectByPrimaryKey("c")).thenReturn(cluster);
        when(store.listAll()).thenReturn(List.of(cluster));
        return cluster;
    }

    /** 卸载使用连接版本比较，仅读取启用状态和版本，不能顺带加载管理凭据。 */
    @Test
    void enabledRevisionIsAlwaysReadFromCurrentClusterState() {
        KubernetesClientFactory factory = replica();
        register(11L, true);
        assertThat(factory.enabledConnectionRevision("c")).isEqualTo(11L);
        register(12L, true);
        assertThat(factory.enabledConnectionRevision("c")).isEqualTo(12L);
        register(13L, false);
        assertThatThrownBy(() -> factory.enabledConnectionRevision("c")).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> factory.enabledConnectionRevision("absent")).isInstanceOf(CloudPlatformException.class);
        verify(store, never()).selectByPrimaryKey(any());
    }

    /** 已启用的集群没有 kubeconfig 时，创建客户端必须报告配置缺失，不能误报用户会话过期。 */
    @Test
    void enabledClusterWithoutKubeconfigReportsMissingConfiguration() {
        K8sCluster cluster = register(1, true);
        cluster.setKubeconfig(null);
        KubernetesClientFactory factory = new KubernetesClientFactory();
        ReflectionTestUtils.setField(factory, "k8sClusterMapper", store);

        assertThatThrownBy(() -> factory.getAdminClient("c"))
                .isInstanceOfSatisfying(CloudPlatformException.class, error -> {
                    assertThat(error.getCode()).isEqualTo(10055);
                    assertThat(error.getMsg()).isEqualTo("kube config 不存在");
                });
    }

    @Test
    void everyReplicaRotatesOnAccessAndRefusesDisabledOrDeletedCluster() {
        register(1, true);
        KubernetesClientFactory first = replica();
        KubernetesClientFactory second = replica();
        KubernetesClient previous = second.getAdminClient("c");
        KubernetesClient previousTenant = second.getTenantClient("c", "t");
        assertThat(second.getAdminClient("c")).isSameAs(previous);
        assertThat(second.getTenantClient("c", "t")).isSameAs(previousTenant);
        first.getAdminClient("c");

        register(2, true);
        first.evictAdminClient("c");
        KubernetesClient newTenant = second.getTenantClient("c", "t");
        assertThat(newTenant).isNotSameAs(previousTenant);
        assertThat(second.getAdminClient("c")).isNotSameAs(previous);
        verify(previous).close();
        verify(previousTenant).close();

        register(3, false);
        assertThatThrownBy(() -> second.getTenantClient("c", "t")).isInstanceOf(CloudPlatformException.class);
        verify(newTenant).close();
        assertThatThrownBy(() -> first.adminKubeconfig("c")).isInstanceOf(CloudPlatformException.class);
        register(4, true);
        KubernetesClient reactivated = second.getAdminClient("c");
        when(store.selectConnectionState("c")).thenReturn(null);
        assertThatThrownBy(() -> second.getAdminClient("c")).isInstanceOf(CloudPlatformException.class);
        verify(reactivated).close();
    }

    @Test
    void idleReplicaClosesOldConnectionsOnProbeAndIgnoresOlderSnapshot() {
        register(7, true);
        KubernetesClientFactory factory = replica();
        KubernetesClient admin = factory.getAdminClient("c");
        KubernetesClient tenant = factory.getTenantClient("c", "t");
        register(6, false);
        factory.probeAllClusters();
        verify(admin, never()).close();
        register(8, false);
        factory.probeAllClusters();
        verify(admin).close();
        verify(tenant).close();
    }
}
