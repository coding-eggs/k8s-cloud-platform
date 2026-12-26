package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.ComponentHealth.Target;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;

import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 校验组件健康端点的集群访问边界、允许的命名空间和目标范围。 */
class ComponentHealthControllerTest {

    private static final String APPS = "/apis/apps/v1/namespaces/calico-system/";
    private static final Target CALICO = new Target("calico", "calico-system", "daemonset", "calico-node", 3, 4);

    /** 即使目标属于允许范围，集群访问被拒时也不能为诊断获取管理员客户端。 */
    @Test
    void clusterAccessDenialPrecedesDiagnostics() {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        ComponentHealthController controller = new ComponentHealthController(factory, access, List.of("calico-system"));
        IllegalStateException denied = new IllegalStateException("denied");
        doThrow(denied).when(access).assertClusterAccess("c1");

        assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1", List.of(CALICO))))
                .isSameAs(denied);
        verifyNoInteractions(factory);
    }

    /** 查询数量和前缀受限，合法请求保留重复目标及提交顺序。 */
    @Test
    void adminLiveQueriesKeepOrderLimitPrefixAndRestrictGpuNamespace() throws Exception {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        ComponentHealthController controller = new ComponentHealthController(factory, access, List.of("calico-system"));
        Target gpu = new Target("gpu-operator", "gpu-operator", "daemonset", "platform-wsl-*", null, null);
        Target other = new Target("calico", "calico-system", "deployment", "calico-kube-controllers", null, null);
        // GPU 命名空间只接受指定组件和资源类型，通配符只能在实时查询的末尾出现。
        for (Target invalid : List.of(new Target("calico", "gpu-operator", "daemonset", "platform-*", null, null),
                new Target("gpu-operator", "gpu-operator", "statefulset", "platform-*", null, null),
                new Target("calico", "calico-system", "deployment", "calico", 1, null),
                new Target("calico", "calico-system", "deployment", "calico-*", 1, 2),
                new Target("calico", "calico-system", "deployment", "aa*", null, null),
                new Target("calico", "calico-system", "deployment", "cal*ico*", null, null))) {
            assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1", List.of(gpu, invalid))))
                    .hasMessageContaining("允许探测");
        }
        assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1", Collections.nCopies(65, gpu))))
                .hasMessageContaining("允许探测");
        verifyNoInteractions(factory);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            when(factory.getAdminClient("c1")).thenReturn(api.client);
            api.get("/apis/apps/v1/namespaces/gpu-operator/daemonsets", Map.of("items", List.of()));
            api.get(APPS + "deployments", Map.of("items", List.of()));
            List<ComponentHealth> result =
                    controller.diagnose(new ComponentHealth.Query("c1", List.of(other, gpu, other))).getData();
            assertThat(result).extracting(ComponentHealth::code).containsExactly("calico", "gpu-operator", "calico");
            assertThat(result).allSatisfy(r -> assertThat(r.workloads()).isEmpty());
        }
    }

    /** 命名空间不在白名单内时，端点完成平台和集群边界校验后直接拒绝。 */
    @Test
    void endpointRequiresPlatformScopeAndRestrictsNamespaces() {
        KubernetesClientFactory factory = mock(KubernetesClientFactory.class);
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        ComponentHealthController controller = new ComponentHealthController(factory, access, List.of("kube-system"));
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.diagnose(new ComponentHealth.Query("c1", List.of(CALICO))))
                .hasMessageContaining("允许探测");
        verify(access).assertClusterAccess("c1");
        verifyNoInteractions(factory);
    }
}
