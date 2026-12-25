package com.coding.platformapi.services.overview;

import com.coding.data.models.system.StatusCount;
import com.coding.platformapi.models.overview.AlertBreakdown;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.NamespaceSeverityCount;
import com.coding.platformapi.models.overview.CountBreakdown;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证应用状态与概览统计分组的对应。 */
class OverviewBucketsTest {

    private static StatusCount sc(String status, long count) {
        StatusCount s = new StatusCount();
        s.setStatus(status);
        s.setCount(count);
        return s;
    }

    @Test
    void applicationsMapsDraftToUnreleasedAndSkipsDeleting() {
        CountBreakdown b = OverviewBuckets.applications(List.of(sc("READY", 3), sc("DRAFT", 1), sc("DELETING", 2)));

        assertThat(b.total()).isEqualTo(4);
        assertThat(b.byStatus()).containsExactly(
                Map.entry("RUNNING", 3L), Map.entry("DEPLOYING", 0L),
                Map.entry("UNRELEASED", 1L), Map.entry("FAILED", 0L),
                Map.entry("OFFLINE", 0L));
    }

    @Test
    void pipelinesFoldTimeoutIntoFailedAndNullIntoNever() {
        CountBreakdown b = OverviewBuckets.pipelines(List.of(sc("TIMEOUT", 1), sc("FAILED", 2), sc(null, 4)));

        assertThat(b.total()).isEqualTo(7);
        assertThat(b.byStatus().get("FAILED")).isEqualTo(3L);
        assertThat(b.byStatus().get("NEVER")).isEqualTo(4L);
    }

    @Test
    void alertsBucketUnknownSeverityAsOther() {
        List<AlertBreakdown.NamespaceAlerts> scopes = OverviewBuckets.namespaceAlerts("cluster-a", List.of(
                new NamespaceSeverityCount("demo", "Critical", 1),
                new NamespaceSeverityCount("demo", "warning", 2),
                new NamespaceSeverityCount(null, null, 1),
                new NamespaceSeverityCount("demo", "info", 3)));
        AlertBreakdown b = OverviewBuckets.alertBreakdown(scopes);

        assertThat(b.byStatus()).containsEntry("CRITICAL", 1L).containsEntry("WARNING", 2L).containsEntry("OTHER", 4L);
        assertThat(b.total()).isEqualTo(7);
        assertThat(b.byNamespace()).hasSize(2);
        assertThat(b.byNamespace().getFirst().clusterId()).isEqualTo("cluster-a");
        assertThat(b.byNamespace().getFirst().namespace()).isEqualTo("demo");
        assertThat(b.byNamespace().getFirst().total()).isEqualTo(6);
        assertThat(b.byNamespace().getLast().namespace()).isNull();
    }

    @Test
    void sumOfOnlyUnavailablePartsIsNull() {
        assertThat(OverviewBuckets.sum(Arrays.asList(null, null))).isNull();
        assertThat(OverviewBuckets.sum(List.of()).total()).isZero();
    }

    @Test
    void middlewareWithUnknownStatusIsUnavailable() {
        assertThat(OverviewBuckets.middleware(List.of("READY", "UNKNOWN"))).isNull();
    }

    @Test
    void middlewareDegradedIsAbnormal() {
        CountBreakdown b = OverviewBuckets.middleware(Arrays.asList("READY", "DEGRADED", "FAILED", "CREATING"));

        assertThat(b.byStatus()).containsEntry("NORMAL", 1L).containsEntry("ABNORMAL", 2L).containsEntry("PROCESSING", 1L);
        assertThat(b.total()).isEqualTo(4);
    }
}
