package com.coding.common.models.k8s;

import org.junit.jupiter.api.Test;
import java.time.Instant;
import static org.junit.jupiter.api.Assertions.*;

/** 验证错过计划时间和夏令时切换时的触发次数。 */
class SnapshotScheduleTest {
    @Test void downtimeOnlyCatchesLatestAndResumeSkipsPastOccurrences() {
        SnapshotSchedule clock = new SnapshotSchedule("09:00","Asia/Shanghai");
        long now = Instant.parse("2026-12-10T04:12:00Z").toEpochMilli();
        assertEquals(Instant.parse("2026-12-10T01:00:00Z").toEpochMilli(),clock.latest(now));
        assertEquals(Instant.parse("2026-12-11T01:00:00Z").toEpochMilli(),clock.next(now));
    }

    @Test void dstOverlapRunsOnceAtEarlierOffset() {
        SnapshotSchedule clock = new SnapshotSchedule("01:30","America/New_York");
        long now = Instant.parse("2026-11-01T06:45:00Z").toEpochMilli();
        assertEquals(Instant.parse("2026-11-01T05:30:00Z").toEpochMilli(), clock.latest(now));
        assertEquals(Instant.parse("2026-11-02T06:30:00Z").toEpochMilli(), clock.next(now));
    }
}
