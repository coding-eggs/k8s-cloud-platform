package com.coding.platformapi.services;

import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.PlatformAlertEvent;
import com.coding.platformapi.models.AlertWebhookRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.time.Instant;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证告警报文到事件记录的映射。 */
class AlertIngestServiceTest {

    private PlatformAlertEventMapper mapper;
    private PlatformTenantNamespaceMapper allocs;
    private AlertIngestService svc;

    @BeforeEach
    void setUp() {
        mapper = mock(PlatformAlertEventMapper.class);
        allocs = mock(PlatformTenantNamespaceMapper.class);
        svc = new AlertIngestService(mapper, allocs);
    }

    private static AlertWebhookRequest.Alert alert(String state, String ns, String startsAt) {
        AlertWebhookRequest.Alert a = new AlertWebhookRequest.Alert();
        a.setStatus(state);   // 字符串，不是对象（见 AlertWebhookRequest 的类注释）
        a.setLabels(new LinkedHashMap<>(Map.of(
                "alertname", "HighCPU", "severity", "warning", "namespace", ns == null ? "" : ns)));
        if (ns == null) {
            a.getLabels().remove("namespace");
        }
        a.setAnnotations(Map.of("summary", "CPU 高"));
        a.setStartsAt(startsAt);
        a.setFingerprint("fp-1");
        return a;
    }

    private static PlatformTenantNamespace alloc(String tenantId, String ns) {
        PlatformTenantNamespace r = new PlatformTenantNamespace();
        r.setTenantId(tenantId);
        r.setNamespace(ns);
        return r;
    }

    /** 基本落库：字段从 payload 拆对。 */
    @Test
    void ingest_maps_the_payload_onto_the_row() {
        when(allocs.selectByClusterAndNs("c1", "my-app")).thenReturn(List.of(alloc("t1", "my-app")));

        int n = ingestCount("c1", List.of(alert("firing", "my-app", "2026-10-17T10:00:00Z")));

        assertThat(n).isEqualTo(1);
        PlatformAlertEvent row = captured();
        assertThat(row.getClusterId()).isEqualTo("c1");
        assertThat(row.getAlertname()).isEqualTo("HighCPU");
        assertThat(row.getSeverity()).isEqualTo("warning");
        assertThat(row.getNamespace()).isEqualTo("my-app");
        assertThat(row.getStatus()).isEqualTo("firing");
        assertThat(row.getFingerprint()).isEqualTo("fp-1");
        assertThat(row.getLabels()).contains("\"alertname\":\"HighCPU\"");
        assertThat(row.getEndsAt()).isNull();
    }

    /** resolved 带 endsAt（firing 时 endsAt 是"预计结束"，也要照存 —— 但 status 才是判据）。 */
    @Test
    void a_resolved_alert_carries_ends_at() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));
        AlertWebhookRequest.Alert a = alert("resolved", "ns", "2026-10-17T10:00:00Z");
        a.setEndsAt("2026-10-17T10:30:00Z");

        svc.ingest("c1", List.of(a));

        PlatformAlertEvent row = captured();
        assertThat(row.getStatus()).isEqualTo("resolved");
        assertThat(row.getEndsAt()).isEqualTo(Date.from(Instant.parse("2026-10-17T10:30:00Z")));
    }

    /**
     * ⚠️ startsAt 缺失或解析不了 → **跳过该条**，不写半行。
     * 理由：startsAt 是幂等键的一半，缺了它每次重推都会插新行 —— 那比丢一条更糟。
     */
    @Test
    void an_alert_without_a_parseable_starts_at_is_skipped() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));

        assertThat(ingestCount("c1", List.of(alert("firing", "ns", "not-a-timestamp")))).isZero();
        verify(mapper, never()).upsert(any());
    }

    /**
     * ⚠️ 幂等键的语义靠 SQL 的 ON DUPLICATE KEY UPDATE 承担 ——
     * 本层要做的是**每次都给同一个 (clusterId, fingerprint, startsAt)**，
     * 而不是在 Java 里先查后写（那有并发窗口）。
     */
    @Test
    void ingest_always_calls_upsert_never_a_select_then_insert() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));

        svc.ingest("c1", List.of(alert("firing", "ns", "2026-10-17T10:00:00Z")));

        verify(mapper, times(1)).upsert(any());
        verify(mapper, never()).deleteById(any());
    }

    /**
     * ⚠️ firing 告警的 endsAt 是**零值时间** {@code 0001-01-01T00:00:00Z}（表示"未结束"），
     * 落库前必须归一成 null —— 否则库里会出现公元 1 年的结束时间。
     */
    @Test
    void a_zero_ends_at_is_normalised_to_null() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));
        AlertWebhookRequest.Alert a = alert("firing", "ns", "2026-10-17T10:00:00Z");
        a.setEndsAt("0001-01-01T00:00:00Z");

        svc.ingest("c1", List.of(a));

        assertThat(captured().getEndsAt()).isNull();
    }

    /** startsAt 归一：带小数秒的 RFC3339 解析成 Date 后，毫秒位稳定。 */
    @Test
    void starts_at_is_parsed_to_a_stable_millisecond_instant() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));

        svc.ingest("c1", List.of(alert("firing", "ns", "2026-10-17T10:00:00.123456Z")));

        assertThat(captured().getStartsAt()).isEqualTo(Date.from(Instant.parse("2026-10-17T10:00:00.123Z")));
    }

    /**
     * ⚠️ **Review Focus #3**：labels.namespace 缺失（规则是 kubectl 建的、没经平台）
     * → 照常落库（管理员要看得见），namespace 置 null，不抛。
     */
    @Test
    void a_missing_namespace_label_still_ingests_with_a_null_namespace() {
        int n = ingestCount("c1", List.of(alert("firing", null, "2026-10-17T10:00:00Z")));

        assertThat(n).isEqualTo(1);
        assertThat(captured().getNamespace()).isNull();
    }

    /** namespace 不在任何分配里 → 照常落库（管理员可见），不抛、不丢。 */
    @Test
    void a_namespace_outside_every_allocation_still_ingests() {
        when(allocs.selectByClusterAndNs("c1", "kube-system")).thenReturn(List.of());

        int n = ingestCount("c1", List.of(alert("firing", "kube-system", "2026-10-17T10:00:00Z")));

        assertThat(n).isEqualTo(1);
        assertThat(captured().getNamespace()).isEqualTo("kube-system");
    }

    /** 一批里混多个命名空间 → 逐条判定（不能只判第一条）。 */
    @Test
    void a_batch_is_resolved_per_alert_not_per_request() {
        when(allocs.selectByClusterAndNs("c1", "ns-a")).thenReturn(List.of(alloc("t1", "ns-a")));
        when(allocs.selectByClusterAndNs("c1", "ns-b")).thenReturn(List.of());

        svc.ingest("c1", List.of(
                alert("firing", "ns-a", "2026-10-17T10:00:00Z"),
                alert("firing", "ns-b", "2026-10-17T10:01:00Z")));

        verify(allocs).selectByClusterAndNs("c1", "ns-a");
        verify(allocs).selectByClusterAndNs("c1", "ns-b");
        verify(mapper, times(2)).upsert(any());
    }

    /** 数据库故障不能吞掉。成功的会话仍然交给投递引擎。 */
    @Test
    void one_failing_row_reports_failure_and_preserves_the_rest_of_the_batch() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));
        when(mapper.upsert(any()))
                .thenThrow(new RuntimeException("boom"))
                .thenReturn(1);

        PlatformAlertEvent stored = new PlatformAlertEvent();
        stored.setId(27L);
        stored.setStatus("firing");
        when(mapper.selectByEpisode(anyString(), anyString(), any())).thenReturn(stored);

        AlertIngestService.IngestFailure failure = assertThrows(AlertIngestService.IngestFailure.class, () -> svc.ingest("c1", List.of(
                alert("firing", "ns", "2026-10-17T10:00:00Z"),
                alert("firing", "ns", "2026-10-17T10:02:00Z"))));

        assertThat(failure).hasRootCauseMessage("boom");
        assertThat(failure.stored()).containsExactly(stored);
    }

    @Test
    void a_failed_episode_read_back_requires_retry() {
        when(mapper.selectByEpisode(anyString(), anyString(), any())).thenThrow(new RuntimeException("db unavailable"));
        assertThatThrownBy(() -> svc.ingest("c1", List.of(alert("resolved", null, "2026-10-17T10:00:00Z"))))
                .isInstanceOf(AlertIngestService.IngestFailure.class)
                .hasRootCauseMessage("db unavailable");
    }

    @Test
    void invalid_items_are_skipped_individually_without_poisoning_retries() {
        String start = "2026-10-17T10:00:00Z";
        AlertWebhookRequest.Alert noKey = alert("firing", null, start);
        noKey.setFingerprint(" ");
        AlertWebhookRequest.Alert valid = alert("firing", "valid", start);
        List<PlatformAlertEvent> stored = svc.ingest("c1", Arrays.asList(null, noKey, alert("bogus", null, start),
                alert("firing", "a".repeat(254), start), valid));
        assertThat(stored).hasSize(1);
        assertThat(captured().getNamespace()).isEqualTo("valid");
    }

    @Test
    void mixed_batch_only_delivers_the_resolved_state_of_the_same_episode() {
        String start = "2026-10-17T10:00:00Z";
        AlertWebhookRequest.Alert firing = alert("firing", null, start);
        AlertWebhookRequest.Alert resolved = alert("resolved", null, start);
        resolved.setEndsAt("2026-10-17T10:03:30Z");
        List<PlatformAlertEvent> result = svc.ingest("c1", List.of(firing, resolved, firing));
        assertThat(result).extracting(PlatformAlertEvent::getStatus).containsExactly("resolved");
        assertThat(captured().getStatus()).isEqualTo("resolved");
    }

    @Test
    void real_mapper_rejects_late_firing_and_accepts_real_resolution_after_compensation() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate db = new JdbcTemplate(ds);
        db.execute("""
                create table platform_alert_event(id bigint auto_increment primary key, cluster_id varchar,
                  namespace varchar, alertname varchar, severity varchar, status varchar, fingerprint varchar,
                  labels varchar, annotations varchar, starts_at timestamp(3), ends_at timestamp(3), received_at timestamp(3),
                  unique(cluster_id, fingerprint, starts_at))
                """);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformTenantNamespaceMapper.xml"),
                new ClassPathResource("mapper/k8s/PlatformAlertEventMapper.xml"));
        PlatformAlertEventMapper events =
                new SqlSessionTemplate(factory.getObject()).getMapper(PlatformAlertEventMapper.class);
        AlertIngestService service = new AlertIngestService(events, allocs);
        String start = "2026-10-17T10:00:00.123456Z";
        PlatformAlertEvent first = service.ingest("c1", List.of(alert("firing", "ns", start))).getFirst();
        AlertWebhookRequest.Alert resolved = alert("resolved", "ns", start);
        resolved.setEndsAt("2026-10-17T11:00:00Z");
        PlatformAlertEvent completed = service.ingest("c1", List.of(resolved)).getFirst();
        assertThat(completed.getId()).isEqualTo(first.getId());
        assertThat(completed.getStatus()).isEqualTo("resolved");
        // 用固定的旧接收时间确认后到的 firing 无法刷新任何证据字段。
        db.update("update platform_alert_event set received_at='2026-10-17 11:00:01.000' where id=?", first.getId());
        PlatformAlertEvent before = events.selectByEpisode("c1", "fp-1", first.getStartsAt());
        AlertWebhookRequest.Alert stale = alert("firing", "wrong-ns", start);
        stale.getLabels().put("severity", "critical");
        stale.setAnnotations(Map.of("summary", "stale"));
        assertThat(service.ingest("c1", List.of(stale))).isEmpty();
        assertThat(events.selectByEpisode("c1", "fp-1", first.getStartsAt())).isEqualTo(before);

        resolved.setEndsAt("2026-10-17T10:30:00.987654Z");
        PlatformAlertEvent corrected = service.ingest("c1", List.of(resolved)).getFirst();
        assertThat(corrected.getEndsAt().toInstant()).isEqualTo(Instant.parse("2026-10-17T10:30:00.987Z"));
        resolved.setEndsAt(null);
        assertThat(service.ingest("c1", List.of(resolved)).getFirst().getEndsAt()).isEqualTo(corrected.getEndsAt());

        AlertWebhookRequest.Alert newEpisode = alert("firing", "ns", "2026-10-17T11:05:00Z");
        newEpisode.setEndsAt("2026-10-17T11:15:00Z");
        PlatformAlertEvent next = service.ingest("c1", List.of(newEpisode)).getFirst();
        assertThat(next.getId()).isNotEqualTo(first.getId());
        assertThat(next.getStatus()).isEqualTo("firing");
        AlertWebhookRequest.Alert noEnd = alert("resolved", "ns", newEpisode.getStartsAt());
        assertThat(service.ingest("c1", List.of(noEnd)).getFirst().getEndsAt()).isNull();
    }

    /** 空批次 → 0，不炸。 */
    @Test
    void an_empty_batch_is_a_no_op() {
        assertThat(ingestCount("c1", List.of())).isZero();
        verifyNoInteractions(mapper);
    }

    /** alertname 缺失（理论上不该有，但 payload 是外部输入）→ 跳过该条并记 warn，不写半行。 */
    @Test
    void an_alert_without_an_alertname_is_skipped() {
        AlertWebhookRequest.Alert bad = alert("firing", "ns", "2026-10-17T10:00:00Z");
        bad.getLabels().remove("alertname");

        assertThat(svc.ingest("c1", List.of(bad))).isEmpty();
        verify(mapper, never()).upsert(any());
    }

    /**
     * 返回落库后的行（**含 id**），供投递引擎用。
     * id 必须回查：MySQL 的 ON DUPLICATE KEY UPDATE 只在"真插入"时回填自增 id。
     */
    @Test
    void ingest_returns_the_upserted_events_with_ids() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));
        PlatformAlertEvent stored = new PlatformAlertEvent();
        stored.setId(42L);
        stored.setAlertname("HighCPU");
        when(mapper.selectByEpisode(eq("c1"), eq("fp-1"), any())).thenReturn(stored);

        List<PlatformAlertEvent> out = svc.ingest("c1",
                List.of(alert("firing", "ns", "2026-10-17T10:00:00Z")));

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getId()).isEqualTo(42L);
    }

    /**
     * 回查返回空（如并发删除）→ 行照常算落库，但**没有 id**。查询异常另走 503 重试。
     * 投递端看到 null id 会跳过它（投递记录按 event_id 去重，null 没法记）。
     */
    @Test
    void a_row_whose_id_cannot_be_read_back_is_returned_without_an_id() {
        when(allocs.selectByClusterAndNs(anyString(), anyString())).thenReturn(List.of(alloc("t1", "ns")));
        when(mapper.selectByEpisode(anyString(), anyString(), any())).thenReturn(null);

        List<PlatformAlertEvent> out = svc.ingest("c1",
                List.of(alert("firing", "ns", "2026-10-17T10:00:00Z")));

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getId()).isNull();
    }

    /** 成功条数口径：老调用方要数字，这里只是把 list 折成 size。 */
    private int ingestCount(String clusterId, List<AlertWebhookRequest.Alert> alerts) {
        return svc.ingest(clusterId, alerts).size();
    }

    private PlatformAlertEvent captured() {
        ArgumentCaptor<PlatformAlertEvent> c = ArgumentCaptor.forClass(PlatformAlertEvent.class);
        verify(mapper).upsert(c.capture());
        return c.getValue();
    }
}
