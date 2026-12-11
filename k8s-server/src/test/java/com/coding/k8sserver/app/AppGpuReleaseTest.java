package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.services.GpuQuotaManagement;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class AppGpuReleaseTest {
    private static final String HASH = "ab".repeat(32);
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
                  annotations: {platform.coding/gpu-template: "%s"}
                spec:
                  affinity:
                    nodeAffinity:
                      requiredDuringSchedulingIgnoredDuringExecution:
                        nodeSelectorTerms:
                        - matchExpressions:
                          - {key: trusted.pool/type, operator: In, values: [whole]}
                  containers:
                  - name: app
                    image: demo:v1
                    resources:
                      limits: {%s: "1"}
            """.formatted(name, spec, HASH, key);
    }

    private static View quota(long balance) {
        return new View("uid",3,"EFFECTIVE",null,true, List.of(
                new Row(RTX, "nvidia.com/gpu", "ADMISSION", 2L, 2L-balance, balance, List.of(Map.of("trusted.pool/type", "whole"))),
                new Row(A100, "devices.example/a100", "NATIVE_KEY", 5L, 0L, 5L, List.of(Map.of("trusted.pool/type", "whole")))
        ), Map.of());
    }

    @Test
    void publicationChecksLiveQuotaPerSpecAndCreditsOnlyAlreadyCreatedReplicas() throws Exception {
        try (var api = new KubernetesApiFixture()) {
            var quotas = mock(GpuQuotaManagement.class);
            var clients = mock(KubernetesClientFactory.class);
            when(clients.getAdminClient("c1")).thenReturn(api.client);
            api.get("/apis/apps/v1", Map.of("kind", "APIResourceList", "apiVersion", "v1", "groupVersion", "apps/v1",
                    "resources", List.of(Map.of("name", "deployments", "kind", "Deployment", "namespaced", true))));
            when(quotas.read(new Query("c1","demo"))).thenReturn(quota(0));
            var release = new AppGpuRelease(quotas, clients);
            var stable = workload("shop-api", RTX, "nvidia.com/gpu");
            var rtxCanary = workload("shop-api-canary", RTX, "nvidia.com/gpu");
            var a100Canary = workload("shop-api-canary", A100, "devices.example/a100");
            String stablePath = "/apis/apps/v1/namespaces/demo/deployments/shop-api";
            assertThatThrownBy(() -> release.check("c1", stable, null)).hasMessageContaining(RTX).hasMessageContaining("配额不足");
            assertThatThrownBy(() -> release.check("c1", stable + "---\n" + rtxCanary, quota(1)))
                    .hasMessageContaining("需新增 2 张");
            var live = new KubernetesSerialization().unmarshal(stable, io.fabric8.kubernetes.api.model.apps.Deployment.class);
            live = new DeploymentBuilder(live).editMetadata().withGeneration(7L).endMetadata()
                    .withNewStatus().withObservedGeneration(7L).withUpdatedReplicas(1).endStatus().build();
            api.get(stablePath, live);
            assertThatCode(() -> release.check("c1", stable, null)).doesNotThrowAnyException();
            assertThatCode(() -> release.check("c1", stable + "---\n" + a100Canary, null)).doesNotThrowAnyException();
            assertThatThrownBy(() -> release.check("c1", stable + "---\n" + rtxCanary, null)).hasMessageContaining(RTX);
            assertThatThrownBy(() -> release.check("c1", stable.replace(HASH, "de".repeat(32)), null))
                    .hasMessageContaining(RTX);
            // Old Pods still hold the quota and the new generation has not been observed.
            var rolling = new DeploymentBuilder(live).editStatus().withObservedGeneration(6L)
                    .withUpdatedReplicas(0).endStatus().build();
            api.get(stablePath, rolling);
            assertThatCode(() -> release.check("c1", stable + "---\n" + a100Canary, null)).doesNotThrowAnyException();
            assertThatThrownBy(() -> release.check("c1", stable.replace("replicas: 1", "replicas: 2"), null))
                    .hasMessageContaining("需新增 1 张");
            assertThatThrownBy(() -> release.check("c1", stable.replace(HASH, "invalid-old-hash"), null))
                    .hasMessageContaining(RTX);

            // The same syntactically valid annotation on a different image is not proof of an unchanged template.
            var forged = stable.replace("demo:v1", "demo:v2");
            var expected = com.coding.k8sserver.kube.ManifestApplier.parse(forged).getFirst();
            api.dryRunApply(stablePath, expected);
            assertThatThrownBy(() -> release.check("c1", forged, null)).hasMessageContaining(RTX);

            // Cluster-defaulted fields are retained on a replay of the same Helm input.
            var defaulted = new DeploymentBuilder(rolling).editSpec().editTemplate().editSpec()
                    .withDnsPolicy("ClusterFirst").endSpec().endTemplate().endSpec().build();
            api.get(stablePath, defaulted);
            var projected = com.coding.k8sserver.kube.ManifestApplier.parse(
                    stable.replace("      affinity:", "      dnsPolicy: ClusterFirst\n      affinity:")).getFirst();
            api.dryRunApply(stablePath, projected);
            assertThatCode(() -> release.check("c1", stable + "---\n" + a100Canary, null)).doesNotThrowAnyException();
            assertThatThrownBy(() -> release.check("c1", stable.replace("values: [whole]", "values: [stale]"), null))
                    .hasMessageContaining("节点约束");
        }
    }

    @Test
    void approvalMustBeEffectiveForThisSpecEvenIfAnotherHasCapacity() {
        var view = quota(0);
        assertThatThrownBy(() -> AppGpuRelease.approved(view,"unknown")).hasMessageContaining("未获批");
        assertThatThrownBy(() -> AppGpuRelease.approved(new View("uid", 4,"PENDING",null,true,view.rows(),Map.of()),A100))
                .hasMessageContaining("尚未生效");
    }
}
