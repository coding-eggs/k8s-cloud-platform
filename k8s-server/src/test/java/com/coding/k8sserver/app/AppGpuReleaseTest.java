package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8sserver.services.GpuQuotaManagement;
import org.junit.jupiter.api.Test;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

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
    void releaseChecksDeclaredReplicasAndLetsKubernetesAccountForRunningPods() {
        var service = new AppGpuRelease(mock(GpuQuotaManagement.class));
        String stable = workload("api",RTX,"deviceclass.resource.kubernetes.io/"+RTX);
        String canary = workload("canary",RTX,"deviceclass.resource.kubernetes.io/"+RTX);
        assertThatCode(() -> service.check("c",stable+"---\n"+canary,quota(0))).doesNotThrowAnyException();
        assertThatThrownBy(() -> service.check("c",stable.replace("replicas: 1","replicas: 2")+"---\n"+canary,quota(0)))
                .hasMessageContaining("声明 3 张");
        assertThatThrownBy(() -> service.check("c",stable.replace("/"+RTX,"/"+A100),quota(2)))
                .hasMessageContaining("资源键不符");
    }

    @Test
    void approvalMustBeEffectiveForThisSpecEvenIfAnotherHasCapacity() {
        var view = quota(0);
        assertThatThrownBy(() -> AppGpuRelease.approved(view,"unknown")).hasMessageContaining("未获批");
        assertThatThrownBy(() -> AppGpuRelease.approved(new View("uid", 4,"PENDING",null,view.rows()),A100))
                .hasMessageContaining("尚未生效");
    }
}
