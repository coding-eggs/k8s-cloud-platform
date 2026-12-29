package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.FiringEpisode;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.RecoveryTarget;
import com.coding.platformapi.metrics.PromRulesClient;
import com.coding.platformapi.metrics.PromRulesClient.AlertRuleSnapshot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 补偿未收到 resolved 的历史会话。只修正事件状态，不补发历史通知。
 * 实例仍存在、规则不可用或快照不完整时保留 firing。重启后重新采样。
 */
@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnProperty(name = "platform.alert.recovery.enabled", matchIfMissing = true)
public class AlertRecoveryService {
    private static final Duration GRACE = Duration.ofMinutes(10);
    private static final Duration CONFIRM_AFTER = Duration.ofMinutes(1);
    private static final Duration MAX_GAP = Duration.ofMinutes(10);
    private static final int PAGE_SIZE = 250;

    // 仅以两侧同时具有、且值不同的资源标签区分实例。Alertmanager 可能补充外部标签或改写路由标签。
    private static final Set<String> IDENTITY = Set.of("namespace", "pod", "node", "instance", "container",
            "deployment", "statefulset", "daemonset", "service", "persistentvolumeclaim", "persistentvolume");
    private final PlatformAlertEventMapper events;
    private final PromRulesClient prometheus;
    private final JsonMapper json = JsonMapper.builder().build();
    private final AtomicBoolean running = new AtomicBoolean();

    /**
     * 区分恢复目标与事件的组合键。
     *
     * @param target 恢复目标
     * @param id 关联记录标识
     */
    private record Key(RecoveryTarget target, long id) {}
    /**
     * 用于核对告警恢复时序的观测时间。
     *
     * @param receivedAt 告警接收时间
     * @param nextStart 下一次告警开始时间
     * @param evaluatedAt 规则评估时间
     * @param seenAt 观测时间
     */
    private record Observation(Date receivedAt, Date nextStart, Instant evaluatedAt, Instant seenAt) {
        boolean stillApplies(FiringEpisode event, Instant now) {
            return receivedAt.equals(event.receivedAt()) && Objects.equals(nextStart, event.nextStart())
                    && !now.isAfter(seenAt.plus(MAX_GAP));
        }
    }
    private Map<Key, Observation> previous = Map.of();

    @Scheduled(fixedDelayString = "${platform.alert.recovery.interval-ms:120000}")
    void tick() {
        // 以原子标记避免同一实例重复启动扫描，这里只约束当前进程。
        if (!running.compareAndSet(false, true)) {
            return;
        }
        // Prometheus 可能跨网段，调度线程还要运行应用发布等任务。
        Thread.startVirtualThread(() -> {
            // 每轮结束都要释放扫描标记，避免一次异常阻止以后的核对。
            try {
                reconcile(Instant.now());
            } catch (RuntimeException e) {
                previous = Map.of();
                log.warn("查询待核对告警失败", FailureDiagnostics.diagnostic(e));
            } finally {
                running.set(false);
            }
        });
    }

    /** 按集群核对仍在告警中的事件。 */
    void reconcile(Instant now) {
        Date cutoff = Date.from(now.minus(GRACE));
        Map<Key, Observation> next = new HashMap<>();
        // 只扫描配置了 Prometheus 且有告警超过宽限期的启用集群。
        for (RecoveryTarget target : events.recoveryTargets(cutoff)) {
            try {
                // 以本轮统一的时间点查询规则快照，空快照不参与恢复判断。
                Map<String, AlertRuleSnapshot> rules =
                        prometheus.alertSnapshot(target.prometheusUrl().replaceAll("/+$", ""), now);
                if (rules.isEmpty()) {
                    continue;
                }
                Map<Key, Observation> pending = new HashMap<>();
                // 暂存本集群的观察结果，核对中途抛错时不把不完整的结果带入下一轮。
                int resolved = checkCluster(target, rules, now, pending);
                next.putAll(pending);
                if (resolved > 0) {
                    log.info("告警核对完成，集群 {} 恢复 {} 条历史告警", target.clusterId(), resolved);
                }
            } catch (RuntimeException e) {
                log.warn("告警核对失败，集群 {} 等待下轮重查，原因 {}", target.clusterId(), e.getClass().getSimpleName());
            }
        }
        previous = next;
    }

    /** 比对单个集群的规则状态和待恢复事件。 */
    private int checkCluster(RecoveryTarget target, Map<String, AlertRuleSnapshot> rules, Instant now,
                             Map<Key, Observation> pending) {
        int resolved = 0;
        long afterId = 0;
        Date cutoff = Date.from(now.minus(GRACE));
        while (true) {
            List<FiringEpisode> page = events.firingPage(target.clusterId(), cutoff, afterId, PAGE_SIZE);
            for (FiringEpisode event : page) {
                AlertRuleSnapshot rule = rules.get(event.alertname());
                if (rule == null || !rule.evaluatedAt().isAfter(event.receivedAt().toInstant())) {
                    continue;
                }
                if (event.nextStart() == null && !absent(event, rule.instances())) {
                    continue;
                }
                Key key = new Key(target, event.id());
                // 首次观察只记录时间。确认恢复还要求等待期已过，且规则已有更新的评估结果。
                Observation first = previous.get(key);
                if (first == null || !first.stillApplies(event, now)) {
                    pending.put(key, new Observation(event.receivedAt(), event.nextStart(), rule.evaluatedAt(), now));
                } else if (now.isBefore(first.seenAt().plus(CONFIRM_AFTER))
                        || !rule.evaluatedAt().isAfter(first.evaluatedAt())) {
                    pending.put(key, first);
                } else {
                    // 同一指纹已进入下一轮时，旧会话最晚于下一轮开始时结束。
                    Date end = event.nextStart() != null ? event.nextStart() : Date.from(now);
                    resolved += events.resolveIfUnchanged(target, event, end);
                }
            }
            if (page.size() < PAGE_SIZE) {
                return resolved;
            }
            afterId = page.getLast().id();
        }
    }

    private boolean absent(FiringEpisode event, List<Map<String, String>> instances) {
        if (event.labels() == null) {
            return false;
        }
        try {
            JsonNode labels = json.readTree(event.labels());
            if (!event.alertname().equals(labels.path("alertname").asString(""))) {
                return false;
            }
            for (Map<String, String> live : instances) {
                boolean distinct = IDENTITY.stream().anyMatch(key -> {
                    String actual = live.get(key);
                    String stored = labels.path(key).asString("");
                    return actual != null && !actual.isBlank() && !stored.isBlank() && !actual.equals(stored);
                });
                if (!distinct) {
                    return false;
                }
            }
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
