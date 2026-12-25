package com.coding.platformapi.services;

import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.FiringEpisode;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.NamespaceSeverityCount;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.RecoveryTarget;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.data.models.k8s.PlatformAlertEventQuery;
import com.coding.platformapi.metrics.PromRulesClient;
import com.coding.platformapi.metrics.PromRulesClient.AlertRuleSnapshot;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证延迟到达的告警对已恢复事件的影响。 */
class AlertRecoveryMapperTest {
    private static final RecoveryTarget TARGET = new RecoveryTarget("c", "http://prometheus:9090");
    private static final Date CUTOFF = at(900);
    private JdbcTemplate db;
    private PlatformAlertEventMapper alerts;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach
    void setup() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("""
                create table k8s_cluster(cluster_id varchar primary key, prometheus_url varchar,
                    enabled int default 1, deleted_at timestamp)
                """);
        db.update("insert into k8s_cluster(cluster_id, prometheus_url) values (?, ?)",
                TARGET.clusterId(), TARGET.prometheusUrl());
        db.execute("""
                create table platform_alert_event(
                    id bigint auto_increment primary key, cluster_id varchar not null, namespace varchar,
                    alertname varchar not null, severity varchar, status varchar not null, fingerprint varchar not null,
                    labels varchar, annotations varchar, starts_at timestamp(3) not null, ends_at timestamp(3),
                    received_at timestamp(3) not null, unique(cluster_id, fingerprint, starts_at))
                """);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/k8s/PlatformAlertEventMapper.xml"));
        alerts = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformAlertEventMapper.class);
    }

    @Test
    void lateFiringCannotReopenOrRewriteAResolvedEpisodeButANewStartCanFire() {
        PlatformAlertEvent first = fire("c", "HighCPU", "cpu", 101, 110);
        PlatformAlertEvent resolved = resolve(first, 120, 130);
        assertThat(resolved.getId()).isEqualTo(first.getId());
        assertThat(resolved.getStatus()).isEqualTo("resolved");
        assertThat(resolved.getEndsAt()).isEqualTo(at(120));

        first.setReceivedAt(at(140));
        first.setNamespace("other");
        first.setSeverity("info");
        first.setLabels("{}");
        first.setAnnotations("{}");
        alerts.upsert(first);
        assertThat(read(first)).isEqualTo(resolved);
        assertThat(firingIds()).isEmpty();
        assertThat(alerts.countFiringByNamespace("c", null, null)).isEmpty();

        PlatformAlertEvent next = fire("c", "HighCPU", "cpu", 151, 160);
        fire("c", "Watchdog", "heartbeat", 170, 180);
        assertThat(next.getId()).isNotEqualTo(first.getId());
        assertThat(read(first)).isEqualTo(resolved);
        assertThat(firingIds()).containsExactly(next.getId());
        assertThat(alerts.countFiringByNamespace("c", null, null))
                .containsExactly(new NamespaceSeverityCount("demo", "critical", 1));
    }

    @Test
    void targetsRequireAnEnabledConfiguredClusterWithAnOldRealFiring() {
        db.execute("""
                insert into k8s_cluster values
                  ('off','http://off',0,null), ('deleted','http://deleted',1,current_timestamp),
                  ('missing',null,1,null), ('blank','   ',1,null)
                """);
        for (String cluster : List.of("off", "deleted", "missing", "blank")) {
            fire(cluster, "HighCPU", "cpu", 100, 110);
        }
        fire("c", "Watchdog", "heartbeat", 100, 110);
        fire("c", "PlatformSelfTest", "platform-self-test", 100, 110);
        fire("c", "HighCPU", "", 100, 110);
        resolve(fire("c", "HighCPU", "done", 100, 110), 120, 130);
        fire("c", "HighCPU", "recent", 100, 900);
        fire("c", "HighCPU", "clock-skew", 900, 890);
        assertThat(alerts.recoveryTargets(CUTOFF)).isEmpty();
        assertThat(alerts.firingPage("c", CUTOFF, 0, 10)).isEmpty();
        fire("c", "HighCPU", "cpu", 100, 899);
        fire("c", "HighCPU", "cpu2", 110, 880);
        assertThat(alerts.recoveryTargets(CUTOFF)).containsExactly(TARGET);
    }

    @Test
    void pageUsesIdOrderAndFindsEarliestLaterStartEvenWhenAlreadyResolved() {
        PlatformAlertEvent last = fire("c", "HighCPU", "cpu", 500, 510);
        PlatformAlertEvent first = fire("c", "HighCPU", "cpu", 100, 110);
        fire("other", "HighCPU", "cpu", 101, 111);
        resolve(fire("c", "OtherName", "cpu", 102, 112), 120, 130);
        resolve(fire("c", "HighCPU", "other", 103, 113), 120, 130);
        resolve(fire("c", "HighCPU", "cpu", 300, 310), 320, 330);

        assertThat(alerts.firingPage("c", CUTOFF, 0, 1)).containsExactly(
                new FiringEpisode(last.getId(), "HighCPU", last.getLabels(), at(500), at(510), null));
        assertThat(alerts.firingPage("c", CUTOFF, last.getId(), 10)).containsExactly(
                new FiringEpisode(first.getId(), "HighCPU", first.getLabels(), at(100), at(110), at(300)));
        assertThat(alerts.firingPage("c", CUTOFF, first.getId(), 10)).isEmpty();
    }

    @Test
    void confirmationPreservesReceiptAndARealRecoveryCanCorrectTheEndTime() {
        PlatformAlertEvent row = fire("c", "HighCPU", "cpu", 101, 111);
        FiringEpisode episode = alerts.firingPage("c", CUTOFF, 0, 1).getFirst();
        assertThat(alerts.resolveIfUnchanged(TARGET, episode, at(950))).isOne();
        assertThat(alerts.resolveIfUnchanged(TARGET, episode, at(970))).isZero();
        PlatformAlertEvent confirmed = read(row);
        assertThat(confirmed.getStatus()).isEqualTo("resolved");
        assertThat(confirmed.getEndsAt()).isEqualTo(at(950));
        assertThat(confirmed.getReceivedAt()).isEqualTo(row.getReceivedAt());
        assertThat(firingIds()).isEmpty();
        assertThat(alerts.countFiringByNamespace("c", null, null)).isEmpty();

        PlatformAlertEvent corrected = resolve(row, 400, 980);
        assertThat(corrected.getEndsAt()).isEqualTo(at(400));
        assertThat(corrected.getReceivedAt()).isEqualTo(at(980));
        corrected.setEndsAt(null);
        corrected.setReceivedAt(at(990));
        alerts.upsert(corrected);
        assertThat(read(row).getEndsAt()).isEqualTo(at(400));
    }

    @Test
    void confirmationRejectsRepushAndClusterChangesDuringTheCheck() {
        PlatformAlertEvent row = fire("c", "HighCPU", "cpu", 101, 111);
        FiringEpisode episode = alerts.firingPage("c", CUTOFF, 0, 1).getFirst();
        PlatformAlertEvent resent = fire("c", "HighCPU", "cpu", 101, 112);
        assertThat(alerts.resolveIfUnchanged(TARGET, episode, at(950))).isZero();
        assertThat(read(row)).isEqualTo(resent);

        FiringEpisode fresh = alerts.firingPage("c", CUTOFF, 0, 1).getFirst();
        db.update("update k8s_cluster set enabled=0 where cluster_id='c'");
        assertThat(alerts.resolveIfUnchanged(TARGET, fresh, at(950))).isZero();
        db.update("update k8s_cluster set enabled=1, prometheus_url='http://changed' where cluster_id='c'");
        assertThat(alerts.resolveIfUnchanged(TARGET, fresh, at(950))).isZero();
        assertThat(read(row)).isEqualTo(resent);
    }

    @Test
    void reconcileTheHistoricalBacklogWithoutClosingAnyOfTheFortyLiveInstances() {
        // 与现场相同的规则分布。三类同名告警同时存在旧实例和当前实例。
        Map<String, Integer> active = Map.ofEntries(
                Map.entry("AlertmanagerClusterCrashlooping", 0), Map.entry("KubeDeploymentReplicasMismatch", 2),
                Map.entry("KubePodNotReady", 13), Map.entry("CPUThrottlingHigh", 3), Map.entry("TargetDown", 3),
                Map.entry("KubeDaemonSetRolloutStuck", 11), Map.entry("KubeDaemonSetMisScheduled", 4),
                Map.entry("KubeProxyInstanceUnreachable", 1), Map.entry("KubeletInstanceUnreachable", 1),
                Map.entry("KubeNodeNotReady", 1), Map.entry("KubeNodeUnreachable", 1));
        Map<String, Integer> old = Map.of("AlertmanagerClusterCrashlooping", 9,
                "KubeDeploymentReplicasMismatch", 1, "KubePodNotReady", 1, "CPUThrottlingHigh", 1);
        Map<String, List<Map<String, String>>> instances = new HashMap<>();
        List<Long> liveIds = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : active.entrySet()) {
            String name = entry.getKey();
            String key = name.equals("KubeDeploymentReplicasMismatch") ? "deployment" : "pod";
            List<Map<String, String>> live = new ArrayList<>();
            for (int i = 0; i < entry.getValue() + old.getOrDefault(name, 0); i++) {
                String value = "resource-" + i;
                PlatformAlertEvent event = fire("c", name, name + i, 100 + i, 200);
                event.setLabels("""
                        {"alertname":"%s","namespace":"demo","%s":"%s","prometheus":"monitor/main"}
                        """.formatted(name, key, value));
                alerts.upsert(event);
                if (i < entry.getValue()) {
                    live.add(Map.of("alertname", name, "namespace", "demo", key, value));
                    liveIds.add(event.getId());
                }
            }
            instances.put(name, live);
        }
        PromRulesClient client = mock(PromRulesClient.class);
        when(client.alertSnapshot(eq(TARGET.prometheusUrl()), any())).thenAnswer(call -> {
            Map<String, AlertRuleSnapshot> result = new HashMap<>();
            instances.forEach((name, labels) -> result.put(name, new AlertRuleSnapshot(call.getArgument(1), labels)));
            return result;
        });
        AlertRecoveryService service = new AlertRecoveryService(alerts, client);
        Instant now = at(0).toInstant().plusSeconds(3600);
        service.reconcile(now);
        assertThat(firingIds()).hasSize(52);
        service.reconcile(now.plusSeconds(120));
        assertThat(firingIds()).hasSize(40).containsExactlyInAnyOrderElementsOf(liveIds);
        assertThat(alerts.countFiringByNamespace("c", null, null))
                .containsExactly(new NamespaceSeverityCount("demo", "critical", 40));
        service.reconcile(now.plusSeconds(240));
        assertThat(firingIds()).containsExactlyInAnyOrderElementsOf(liveIds);
    }

    private List<Long> firingIds() {
        PlatformAlertEventQuery query = new PlatformAlertEventQuery();
        query.setClusterId("c");
        query.setStatus("firing");
        query.setExcludeWatchdog(true);
        query.setLimit(200);
        return alerts.query(query).stream().map(PlatformAlertEvent::getId).toList();
    }

    private PlatformAlertEvent fire(String cluster, String name, String fingerprint, int start, int received) {
        PlatformAlertEvent row = new PlatformAlertEvent();
        row.setClusterId(cluster);
        row.setNamespace("demo");
        row.setAlertname(name);
        row.setFingerprint(fingerprint);
        row.setSeverity("critical");
        row.setStatus("firing");
        row.setLabels("{\"alertname\":\"" + name + "\",\"namespace\":\"demo\"}");
        row.setAnnotations("{\"summary\":\"test\"}");
        row.setStartsAt(at(start));
        row.setReceivedAt(at(received));
        alerts.upsert(row);
        return read(row);
    }

    private PlatformAlertEvent resolve(PlatformAlertEvent row, int end, int received) {
        PlatformAlertEvent event = read(row);
        event.setStatus("resolved");
        event.setEndsAt(at(end));
        event.setReceivedAt(at(received));
        alerts.upsert(event);
        return read(row);
    }

    private PlatformAlertEvent read(PlatformAlertEvent row) {
        return alerts.selectByEpisode(row.getClusterId(), row.getFingerprint(), row.getStartsAt());
    }

    private static Date at(int millis) {
        return Date.from(Instant.parse("2026-01-01T00:00:00Z").plusMillis(millis));
    }
}
