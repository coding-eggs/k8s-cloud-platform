package com.coding.common.models.k8s;

import java.time.Instant;
import java.time.LocalTime;
import java.time.LocalDate;
import java.time.ZoneId;

/** One wall-clock occurrence per local date (earlier offset during a DST overlap). */
public record SnapshotSchedule(LocalTime time, ZoneId zone) {
    public SnapshotSchedule(String localTime, String zoneId) {
        this(LocalTime.parse(localTime), ZoneId.of(zoneId));
        if (!localTime.matches("[0-9]{2}:[0-9]{2}")) {
            throw new IllegalArgumentException("时间须使用 HH:mm");
        }
    }

    private long on(LocalDate day) {
        return day.atTime(time).atZone(zone).toInstant().toEpochMilli();
    }

    public long latest(long now) {
        LocalDate day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long today = on(day);
        return today <= now ? today : on(day.minusDays(1));
    }

    public long next(long now) {
        LocalDate day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long today = on(day);
        return today > now ? today : on(day.plusDays(1));
    }
}
