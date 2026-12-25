package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.*;
import org.junit.jupiter.api.Test;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

/** 验证对平台管理的配额键进行局部更新的边界。 */
class GpuNativeQuotaTest {
    private static final String NS = "tenant";
    private static final String UID = "5dbf8f02-bb7e-4f14-94bd-9fcc68f7388a";
    private static final String KEY = "requests.deviceclass.resource.kubernetes.io/rtx";

    @Test void overlaysOnlyOwnedKeysAndRequiresObservedHardAndUsed() {
        Map<String, Long> desired = Map.of(KEY,2L);
        ResourceQuota rq = GpuNativeQuota.desired(null,NS,UID,desired);
        rq.getSpec().getHard().put("requests.cpu",new Quantity("8"));
        assertThat(GpuNativeQuota.effective(rq,NS,UID,desired)).isFalse();
        rq.setStatus(new ResourceQuotaStatusBuilder().withHard(Map.of(KEY,new Quantity("2")))
                .withUsed(Map.of(KEY,new Quantity("1"))).build());
        assertThat(GpuNativeQuota.effective(rq,NS,UID,desired)).isTrue();
        assertThat(GpuNativeQuota.used(rq,"deviceclass.resource.kubernetes.io/rtx")).isEqualTo(1L);
        assertThat(GpuNativeQuota.used(rq,"deviceclass.resource.kubernetes.io/a100")).isNull();
        ResourceQuota updated =
                GpuNativeQuota.desired(rq,NS,UID,Map.of("requests.deviceclass.resource.kubernetes.io/a100",0L));
        assertThat(updated.getSpec().getHard()).containsEntry("requests.cpu",new Quantity("8"))
                .containsEntry(KEY,new Quantity("2"));
        assertThat(GpuNativeQuota.effective(updated,NS,UID,Map.of("requests.deviceclass.resource.kubernetes.io/a100",0L))).isFalse();
        assertThatThrownBy(() -> GpuNativeQuota.desired(rq,NS,"other",desired)).isInstanceOf(IllegalStateException.class);
    }

    @Test void rejectsScopedQuotaAndNameCollision() {
        ResourceQuota rq = GpuNativeQuota.desired(null,NS,UID,Map.of(KEY,1L));
        rq.getSpec().setScopes(List.of("BestEffort"));
        assertThatThrownBy(() -> GpuNativeQuota.desired(rq,NS,UID,Map.of(KEY,1L))).isInstanceOf(IllegalStateException.class);
        ResourceQuota foreign =
                new ResourceQuotaBuilder().withNewMetadata().withName(GpuNativeQuota.NAME).endMetadata().build();
        assertThatThrownBy(() -> GpuNativeQuota.desired(foreign,NS,UID,Map.of(KEY,1L))).isInstanceOf(IllegalStateException.class);
    }
}
