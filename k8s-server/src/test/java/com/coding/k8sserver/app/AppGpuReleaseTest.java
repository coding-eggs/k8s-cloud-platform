package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import org.junit.jupiter.api.Test;
import java.util.List;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证发布时 GPU 申请与副本配置之间的约束。 */
class AppGpuReleaseTest {
    private static final String RTX = "geforce-rtx-4090-24gb", A100 = "a100-80gb";

    private static String workload(String name, String spec, String key) {
        return """
            apiVersion: apps/v1
            kind: Deployment
            metadata: {name: %s, namespace: demo}
            spec:
              replicas: 1
              template:
                metadata:
                  labels: {platform.io/gpu-spec: %s}
                spec:
                  containers:
                  - name: app
                    image: demo:v1
                    resources:
                      limits: {%s: "1"}
            """.formatted(name, spec, key);
    }

    private static View quota(long balance) {
        return new View("uid",3,"EFFECTIVE",null, List.of(
                new Row(RTX, "deviceclass.resource.kubernetes.io/geforce-rtx-4090-24gb", "DRA", 2L, 2L-balance, balance),
                new Row(A100, "deviceclass.resource.kubernetes.io/a100-80gb", "DRA", 5L, 0L, 5L)
        ));
    }

    @Test
    void releaseChecksDeclaredReplicasAndLetsKubernetesAccountForRunningPods() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
            when(clients.getTenantClient("c", "t")).thenReturn(api.client);
            AppGpuRelease service = new AppGpuRelease(mock(GpuQuotaManagement.class), clients);
            String stable = workload("api",RTX,"deviceclass.resource.kubernetes.io/"+RTX);
            String canary = workload("canary",RTX,"deviceclass.resource.kubernetes.io/"+RTX);
            assertThatCode(() -> service.check("c","t",stable+"---\n"+canary,quota(0))).doesNotThrowAnyException();
            assertThatThrownBy(() -> service.check("c","t",stable.replace("replicas: 1","replicas: 2")+"---\n"+canary,quota(0)))
                    .hasMessageContaining("声明 3 张");
            assertThatThrownBy(() -> service.check("c","t",stable.replace("/"+RTX,"/"+A100),quota(2)))
                    .hasMessageContaining("资源键不符");
        }
    }

    @Test
    void approvalMustBeEffectiveForThisSpecEvenIfAnotherHasCapacity() {
        GpuNamespaceQuota.View view = quota(0);
        assertThatThrownBy(() -> AppGpuRelease.approved(view,"unknown")).hasMessageContaining("未获批");
        assertThatThrownBy(() -> AppGpuRelease.approved(new View("uid", 4,"PENDING",null,view.rows()),A100))
                .hasMessageContaining("尚未生效");
    }

    @Test void fullSingleCardRolloutRequiresExplicitOptInOnlyForReplacement() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
            when(clients.getTenantClient("c", "t")).thenReturn(api.client);
            AppGpuRelease service = new AppGpuRelease(mock(GpuQuotaManagement.class), clients);
            String key = "deviceclass.resource.kubernetes.io/" + RTX;
            String path = "/apis/apps/v1/namespaces/demo/deployments/api";
            Deployment old = new DeploymentBuilder().withNewSpec().withReplicas(1).withNewTemplate()
                    .withNewMetadata().addToLabels("platform.io/gpu-spec",RTX).endMetadata()
                    .withNewSpec().addNewContainer().withName("app").withImage("demo:v1")
                    .withNewResources().addToLimits(key,new Quantity("1")).endResources().endContainer().endSpec()
                    .endTemplate().endSpec().withNewStatus().withAvailableReplicas(1).endStatus().build();
            GpuNamespaceQuota.View full =
                    new View("uid",1,"EFFECTIVE",null,List.of(new Row(RTX,key,"DRA",1L,1L,0L,1L)));
            String initial = workload("api",RTX,key);
            String update = initial.replace("demo:v1","demo:v2");
            api.absent(path);
            service.check("c","t",initial,full);
            api.get(path, old);
            service.check("c","t",initial,full);
            assertThatThrownBy(() -> service.check("c","t",update,full)).hasMessageContaining("剩余配额不足");
            GpuNamespaceQuota.View spareQuota =
                    new View("uid",1,"EFFECTIVE",null,List.of(new Row(RTX,key,"DRA",2L,1L,1L,1L)));
            assertThatThrownBy(() -> service.check("c","t",update,spareQuota)).hasMessageContaining("整卡总量不足");
            service.check("c","t",update,quota(1));
            GpuNamespaceQuota.View twoCards =
                    new View("uid",1,"EFFECTIVE",null,List.of(new Row(RTX,key,"DRA",2L,1L,1L,2L)));
            assertThatThrownBy(() -> service.check("c","t",initial.replace(key + ": \"1\"", key + ": \"2\""),twoCards))
                    .hasMessageContaining("剩余配额不足");
            service.check("c","t",update.replace("replicas: 1","replicas: 1\n  strategy: {type: RollingUpdate, rollingUpdate: {maxSurge: 0, maxUnavailable: 1}}"),full);
        }
    }
}
