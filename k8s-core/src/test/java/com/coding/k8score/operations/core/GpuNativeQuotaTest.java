package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class GpuNativeQuotaTest {
    private static final String NS = "tenant";
    private static final String UID = "5dbf8f02-bb7e-4f14-94bd-9fcc68f7388a";
    private static final String KEY = "requests.devices.example/rtx";

    @Test void overlaysOnlyOwnedKeysAndRequiresObservedHardAndUsed() {
        var desired = Map.of(KEY,2L);
        var rq = GpuNativeQuota.desired(null,NS,UID,desired);
        rq.getSpec().getHard().put("requests.cpu",new Quantity("8"));
        assertThat(GpuNativeQuota.effective(rq,NS,UID,desired)).isFalse();
        rq.setStatus(new ResourceQuotaStatusBuilder().withHard(Map.of(KEY,new Quantity("2")))
                .withUsed(Map.of(KEY,new Quantity("1"))).build());
        assertThat(GpuNativeQuota.effective(rq,NS,UID,desired)).isTrue();
        assertThat(GpuNativeQuota.used(rq,"devices.example/rtx")).isEqualTo(1L);
        assertThat(GpuNativeQuota.used(rq,"nvidia.com/gpu")).isNull();
        var updated = GpuNativeQuota.desired(rq,NS,UID,Map.of("requests.nvidia.com/gpu",0L));
        assertThat(updated.getSpec().getHard()).containsEntry("requests.cpu",new Quantity("8"))
                .containsEntry(KEY,new Quantity("0"));
        assertThat(GpuNativeQuota.effective(updated,NS,UID,Map.of("requests.nvidia.com/gpu",0L))).isFalse();
        assertThatThrownBy(() -> GpuNativeQuota.desired(rq,NS,"other",desired)).isInstanceOf(IllegalStateException.class);
    }

    @Test void rejectsScopedQuotaAndNameCollision() {
        var rq = GpuNativeQuota.desired(null,NS,UID,Map.of(KEY,1L));
        rq.getSpec().setScopes(List.of("BestEffort"));
        assertThatThrownBy(() -> GpuNativeQuota.desired(rq,NS,UID,Map.of(KEY,1L))).isInstanceOf(IllegalStateException.class);
        var foreign = new ResourceQuotaBuilder().withNewMetadata().withName(GpuNativeQuota.NAME).endMetadata().build();
        assertThatThrownBy(() -> GpuNativeQuota.desired(foreign,NS,UID,Map.of(KEY,1L))).isInstanceOf(IllegalStateException.class);
    }

    @Test void policiesMatchOnlyOneNamespaceAndDenyUnapprovedKeysAcrossPodSources() {
        var rules = GpuQuotaRules.from(List.of(GpuQuotaRulesTest.node("native","4090","devices.example/rtx",1),
                GpuQuotaRulesTest.node("generic","A100","nvidia.com/gpu",1)));
        var objs = GpuNativeGuard.manifests(NS,UID,rules,Map.of("4090",1L,"A100",2L));
        assertThat(objs).hasSize(6);
        for (int i=0;i<objs.size();i+=2) {
            var policy = objs.get(i);
            var binding = objs.get(i+1);
            assertThat(policy.<String>get("spec","failurePolicy")).isEqualTo("Fail");
            assertThat(policy.<String>get("spec","matchConstraints","namespaceSelector","matchLabels","kubernetes.io/metadata.name")).isEqualTo(NS);
            assertThat(binding.<String>get("spec","policyName")).isEqualTo(policy.getMetadata().getName());
            assertThat(binding.<List<String>>get("spec","validationActions")).containsExactly("Deny");
            GpuNativeQuota.checkOwner(policy,NS,UID);
        }
        String expr = objs.getFirst().get("spec","validations",0,"expression");
        assertThat(expr).contains("devices.example/rtx","nvidia.com/gpu","c.resources.limits","c.resources.requests","object.spec.overhead");
        assertThat(objs.get(2).<List<String>>get("spec","matchConstraints","resourceRules",0,"resources"))
                .containsExactlyInAnyOrder("pods/binding","bindings");
        assertThat(objs.get(4).<String>get("spec","validations",0,"expression")).contains(GpuNativeQuota.NAME,"resourcequota-controller");
    }
}
