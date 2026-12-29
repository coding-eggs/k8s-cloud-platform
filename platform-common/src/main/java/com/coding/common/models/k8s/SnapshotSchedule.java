package com.coding.common.models.k8s;

import java.time.Instant;
import java.time.LocalTime;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * One wall-clock occurrence per local date (earlier offset during a DST overlap).
 *
 * @param time 快照执行时间
 * @param zone 执行时区
 */
public record SnapshotSchedule(LocalTime time, ZoneId zone) {
    /**
     * 按指定时区设置每日快照的本地执行时间。时间或时区解析失败时直接抛出相应的日期时间异常。
     *
     * @param localTime 两位小时和两位分钟组成的 {@code HH:mm} 时间
     * @param zoneId 计算每日触发时刻使用的时区标识
     * @throws IllegalArgumentException 时间可以解析但不符合 {@code HH:mm} 格式
     */
    public SnapshotSchedule(String localTime, String zoneId) {
        this(LocalTime.parse(localTime), ZoneId.of(zoneId));
        if (!localTime.matches("[0-9]{2}:[0-9]{2}")) {
            throw new IllegalArgumentException("时间须使用 HH:mm");
        }
    }

    private long on(LocalDate day) {
        return day.atTime(time).atZone(zone).toInstant().toEpochMilli();
    }

    /** 计算最近的计划触发时刻。 */
    public long latest(long now) {
        LocalDate day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long today = on(day);
        return today <= now ? today : on(day.minusDays(1));
    }

    /** 计算下一次计划触发时刻。 */
    public long next(long now) {
        LocalDate day = Instant.ofEpochMilli(now).atZone(zone).toLocalDate();
        long today = on(day);
        return today > now ? today : on(day.plusDays(1));
    }
}
