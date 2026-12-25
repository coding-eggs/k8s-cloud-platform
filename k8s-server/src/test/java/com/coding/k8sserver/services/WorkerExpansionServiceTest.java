package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.data.models.system.WorkerRegistration;
import org.junit.jupiter.api.Test;
import java.util.List;
import java.util.Set;
import static org.assertj.core.api.Assertions.assertThat;

/** 验证扩容流程中的节点状态及操作约束。 */
class WorkerExpansionServiceTest {
    private final long start = 1700000000123L;
    private final WorkerRegistration worker = new WorkerRegistration();
    {
        worker.setName("wk");
        worker.setIp("10.0.0.2");
        worker.setStartedAt(start);
    }
    private WorkerExpansion.Observed node(String uid, long created, boolean ready, String ip) {
        return new WorkerExpansion.Observed("wk", uid, List.of(ip), created, ready);
    }

    @Test void rejectsBaselineWrongAddressAndOldRegistration() {
        for (WorkerExpansion.Observed node : List.of(node("old", start, true, "10.0.0.2"),
                                node("uid", start - 3000, true, "10.0.0.2"),
                                node("uid", start, true, "10.0.0.3"))) {
            assertThat(WorkerExpansionService.phase(worker, node, Set.of("old"))).isEqualTo("WAITING");
        }
    }

    @Test void waitsForRegistrationThenReadiness() {
        assertThat(WorkerExpansionService.phase(worker, null, Set.of())).isEqualTo("WAITING");
        assertThat(WorkerExpansionService.phase(worker, node("new", start, false, "10.0.0.2"), Set.of()))
                .isEqualTo("REGISTERED");
        assertThat(WorkerExpansionService.phase(worker, node("new", start, true, "10.0.0.2"), Set.of()))
                .isEqualTo("READY");
    }
}
