package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.models.AlertWebhookRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 告警落库。
 *
 * <p><b>幂等</b>：Alertmanager 至少一次投递（投递失败重试、{@code repeat_interval} 到点重推），
 * 同一次 firing 会话会被推很多遍。幂等键 {@code (clusterId, fingerprint, startsAt)} 由
 * SQL 的 ON DUPLICATE KEY UPDATE 承担 —— 本层只负责**每次都给同一组键**，
 * 不做"先查后写"（那有并发窗口）。
 *
 * <p><b>归属</b>：{@code labels.namespace} 是规则作者自报的（平台下发的规则会被代打这个标签，
 * 见 PrometheusRuleService；kubectl 直连建的可以伪造）。本层只做一件事：
 * 该命名空间在分配表里查得到就放行，查不到只记 warn 并照常落库
 * —— 管理员必须看得见"不属于任何租户"的告警，那是排查用的信号。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AlertIngestService {

    private final PlatformAlertEventMapper mapper;
    private final PlatformTenantNamespaceMapper allocs;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    /**
     * 按指纹和开始时间区分同一告警的不同发生周期。
     *
     * @param fingerprint 告警指纹
     * @param startsAt 本次告警开始时间
     */
    private record Episode(String fingerprint, Date startsAt) {}

    /** 批内部分写入或回查失败。已完成的会话可以马上投递，重试由事件和投递的唯一键去重。 */
    public static final class IngestFailure extends RuntimeException {
        private final List<PlatformAlertEvent> stored;

        /**
         * 记录批量接收告警时已处理的事件，保留失败原因。复制事件列表，后续增删不会改变本次失败记录。
         *
         * @param stored 失败前已完成处理并收集的告警事件
         * @param cause 写入或回查告警时的原始异常
         */
        public IngestFailure(List<PlatformAlertEvent> stored, Throwable cause) {
            super("告警落库或回查失败", cause);
            this.stored = List.copyOf(stored);
        }

        public List<PlatformAlertEvent> stored() {
            return stored;
        }
    }

    /**
     * 每批同一会话只分发一次。优先处理恢复，避免批内先触发后恢复时仍通知过期的触发状态。
     * 无效数据逐条跳过。数据库故障等其余会话处理完再报告，由控制器请求 Alertmanager 重试。
     */
    public List<PlatformAlertEvent> ingest(String clusterId, List<AlertWebhookRequest.Alert> alerts) {
        if (alerts == null || alerts.isEmpty()) {
            return List.of();
        }
        Map<Episode, PlatformAlertEvent> episodes = new LinkedHashMap<>();
        for (AlertWebhookRequest.Alert a : alerts) {
            PlatformAlertEvent row = toRow(clusterId, a);
            if (row != null) {
                // 同批次按指纹和开始时间合并。已有恢复记录时，迟到的 firing 或缺少结束时间的消息不能覆盖它。
                episodes.merge(new Episode(row.getFingerprint(), row.getStartsAt()), row, (previous, incoming) ->
                        "resolved".equals(previous.getStatus()) && ("firing".equals(incoming.getStatus())
                                || incoming.getEndsAt() == null) ? previous : incoming);
            }
        }
        List<PlatformAlertEvent> out = new ArrayList<>();
        RuntimeException failure = null;
        for (PlatformAlertEvent row : episodes.values()) {
            try {
                mapper.upsert(row);
                // upsert 命中已有行时不一定回填 id。只分发数据库确认的当前状态，
                // 避免把被 SQL 拦下的旧 firing 当成新通知，也不为它补发一次恢复。
                PlatformAlertEvent stored = mapper.selectByEpisode(clusterId, row.getFingerprint(), row.getStartsAt());
                if (stored != null && "resolved".equals(stored.getStatus()) && "firing".equals(row.getStatus())) {
                    continue;
                }
                out.add(stored == null ? row : stored);
            } catch (RuntimeException e) {
                log.error("告警落库或回查失败，集群={}", clusterId, FailureDiagnostics.diagnostic(e));
                failure = e;
            }
        }
        if (failure != null) {
            throw new IngestFailure(out, failure);
        }
        return out;
    }

    /** 转成表行；返回 null = 这条不可落库（调用方跳过）。 */
    private PlatformAlertEvent toRow(String clusterId, AlertWebhookRequest.Alert a) {
        if (a == null || !("firing".equals(a.getStatus()) || "resolved".equals(a.getStatus()))
                || !StringUtils.hasText(a.getFingerprint()) || a.getFingerprint().length() > 64) {
            log.warn("告警状态或 fingerprint 无效，跳过（cluster={}）", clusterId);
            return null;
        }
        Map<String, String> labels = a.getLabels();
        String alertname = labels != null ? labels.get("alertname") : null;
        if (!StringUtils.hasText(alertname) || tooLong(alertname, 253)
                || tooLong(labels.get("namespace"), 253) || tooLong(labels.get("severity"), 64)) {
            log.warn("告警缺少名称或标签超过字段长度，跳过（cluster={}）", clusterId);
            return null;
        }

        // startsAt 是幂等键的一半：缺了它每次重推都会插新行 —— 那比丢一条更糟
        Date startsAt = parseInstant(a.getStartsAt());
        if (startsAt == null || startsAt.toInstant().isBefore(Instant.EPOCH)) {
            log.warn("告警的 startsAt 缺失或无法解析，跳过（cluster={} alertname={} startsAt={}）",
                    clusterId, alertname, a.getStartsAt());
            return null;
        }

        PlatformAlertEvent row = new PlatformAlertEvent();
        row.setClusterId(clusterId);
        row.setAlertname(alertname);
        row.setFingerprint(a.getFingerprint());
        row.setStatus(a.getStatus());
        row.setSeverity(labels.get("severity"));
        row.setLabels(toJson(labels));
        row.setAnnotations(toJson(a.getAnnotations()));
        row.setStartsAt(startsAt);
        row.setEndsAt(parseEndsAt(a.getEndsAt()));
        row.setReceivedAt(Date.from(Instant.now().truncatedTo(ChronoUnit.MILLIS)));

        String ns = labels.get("namespace");
        row.setNamespace(StringUtils.hasText(ns) ? ns : null);   // 空串归一成 null
        warnIfUnowned(clusterId, row.getNamespace());
        return row;
    }

    private static boolean tooLong(String value, int max) {
        return value != null && value.codePointCount(0, value.length()) > max;
    }

    /** 分配表里查不到只记 warn —— 告警照常落库（管理员要看得见「不属于任何租户」的告警）。 */
    private void warnIfUnowned(String clusterId, String namespace) {
        if (namespace == null) {
            return;
        }
        try {
            List<?> hits = allocs.selectByClusterAndNs(clusterId, namespace);
            if (hits == null || hits.isEmpty()) {
                log.warn("告警的命名空间不在任何租户分配里（cluster={} namespace={}）—— 照常落库，管理员可见",
                        clusterId, namespace);
            }
        } catch (Exception e) {
            log.warn("反查命名空间分配失败（cluster={} namespace={}）",
                    clusterId, namespace, FailureDiagnostics.diagnostic(e));
        }
    }

    /**
     * RFC3339 → Date，**截到毫秒**。
     * <p>Alertmanager 给的时间戳可能带 6 位小数秒，而落库列是 {@code DATETIME(3)} ——
     * 不截断的话唯一键在"读回再比较"时会对不上，同一次会话被当成两次。
     */
    private static Date parseInstant(String rfc3339) {
        if (!StringUtils.hasText(rfc3339)) {
            return null;
        }
        try {
            OffsetDateTime parsed = OffsetDateTime.parse(rfc3339);
            if (parsed.getYear() > 9999) {
                return null;
            }
            return Date.from(parsed.toInstant().truncatedTo(ChronoUnit.MILLIS));
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * endsAt 专用：Alertmanager 对**未结束**的告警发的是零值时间 {@code 0001-01-01T00:00:00Z}，
     * 它不是"结束时间"，落库前归一成 null（否则会存一个公元 1 年的 ends_at）。
     */
    private static Date parseEndsAt(String rfc3339) {
        Date d = parseInstant(rfc3339);
        if (d == null) {
            return null;
        }
        Instant i = d.toInstant();
        return i.isBefore(Instant.EPOCH) ? null : d;   // 公元 1 年 → 早于 1970 → 视作未结束
    }

    private String toJson(Map<String, String> map) {
        if (map == null) {
            return null;
        }
        try {
            return jsonMapper.writeValueAsString(map);
        } catch (Exception e) {
            log.warn("序列化 labels/annotations 失败", FailureDiagnostics.diagnostic(e));
            return null;
        }
    }
}
