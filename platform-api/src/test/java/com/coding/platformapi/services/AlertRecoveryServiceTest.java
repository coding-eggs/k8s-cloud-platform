package com.coding.platformapi.services;

import com.coding.data.mapper.k8s.PlatformAlertEventMapper;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.FiringEpisode;
import com.coding.data.mapper.k8s.PlatformAlertEventMapper.RecoveryTarget;
import com.coding.platformapi.metrics.PromRulesClient;
import com.coding.platformapi.metrics.PromRulesClient.AlertRuleSnapshot;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;

/** 验证规则暂时缺失及恢复可见时的事件处理。 */
class AlertRecoveryServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-23T01:00:00Z");
    private static final RecoveryTarget TARGET = new RecoveryTarget("c1", "http://prom/");
    private static final Map<String, String> LIVE = Map.of("pod", "api", "namespace", "demo");
    private final PlatformAlertEventMapper events = mock(PlatformAlertEventMapper.class);
    private final PromRulesClient client = mock(PromRulesClient.class);
    private final AlertRecoveryService job = new AlertRecoveryService(events, client);

    private static FiringEpisode episode(long id, String labels) {
        return new FiringEpisode(id, "Down", labels, Date.from(NOW.minusSeconds(9000)),
                Date.from(NOW.minusSeconds(4000)), null);
    }

    private static final FiringEpisode OLD = episode(41, """
            {"alertname":"Down","namespace":"demo","pod":"old"}
            """);

    private void candidates(FiringEpisode... rows) {
        when(events.recoveryTargets(any())).thenReturn(List.of(TARGET));
        when(events.firingPage(eq("c1"), any(), eq(0L), anyInt())).thenReturn(List.of(rows));
    }

    private void sample(int seconds, List<Map<String, String>> instances) {
        Instant now = NOW.plusSeconds(seconds);
        when(client.alertSnapshot("http://prom", now)).thenReturn(Map.of("Down", new AlertRuleSnapshot(now, instances)));
        job.reconcile(now);
    }

    @Test
    void missingRuleFailureAndReappearanceBreakConfirmation() {
        candidates(OLD);
        sample(0, List.of());
        when(client.alertSnapshot("http://prom", NOW.plusSeconds(120))).thenThrow(new IllegalStateException());
        job.reconcile(NOW.plusSeconds(120));
        sample(240, List.of());
        job.reconcile(NOW.plusSeconds(360)); // 规则不存在
        sample(480, List.of());
        sample(600, List.of(Map.of("pod", "old")));
        sample(720, List.of());
        verify(events, never()).resolveIfUnchanged(any(), any(), any());
        sample(840, List.of());
        verify(events).resolveIfUnchanged(TARGET, OLD, Date.from(NOW.plusSeconds(840)));
    }

    @Test
    void cannotInferRecoveryFromAgeRoutingChangesOrAmbiguousLabels() {
        candidates(episode(1, "{\"alertname\":\"Down\",\"severity\":\"warning\",\"namespace\":\"demo\"}"),
                episode(2, "{\"alertname\":\"Down\",\"pod\":\"api\",\"prometheus\":\"a\"}"),
                episode(3, "{bad-json"), episode(4, "{}"));
        List<Map<String, String>> active = List.of(LIVE, Map.of("namespace", "other"));
        sample(0, active);
        sample(120, active);
        verify(events, never()).resolveIfUnchanged(any(), any(), any());
    }

    @Test
    void oneEvaluationTwoFastSamplesOrANewWebhookCannotCloseAnEpisode() {
        candidates(OLD);
        sample(0, List.of());
        sample(25, List.of());
        when(client.alertSnapshot("http://prom", NOW.plusSeconds(120)))
                .thenReturn(Map.of("Down", new AlertRuleSnapshot(NOW, List.of())));
        job.reconcile(NOW.plusSeconds(120));
        FiringEpisode resent = new FiringEpisode(OLD.id(), OLD.alertname(), OLD.labels(), OLD.startsAt(),
                Date.from(NOW.minusSeconds(800)), null);
        candidates(resent);
        sample(240, List.of());
        verify(events, never()).resolveIfUnchanged(any(), any(), any());
        sample(360, List.of());
        verify(events).resolveIfUnchanged(TARGET, resent, Date.from(NOW.plusSeconds(360)));
    }

    @Test
    void onlySupersededEpisodeEndsWhenTheSameInstanceFiresAgain() {
        Date newStart = Date.from(NOW.minusSeconds(3600));
        FiringEpisode older =
                new FiringEpisode(1, OLD.alertname(), OLD.labels(), OLD.startsAt(), OLD.receivedAt(), newStart);
        FiringEpisode latest =
                new FiringEpisode(2, OLD.alertname(), OLD.labels(), newStart, Date.from(NOW.minusSeconds(1200)), null);
        candidates(older, latest);
        sample(0, List.of(Map.of("pod", "old")));
        sample(120, List.of(Map.of("pod", "old")));
        verify(events).resolveIfUnchanged(TARGET, older, newStart);
        verify(events, never()).resolveIfUnchanged(any(), eq(latest), any());
    }

    @Test
    void queryFailureIsIsolatedAndOldObservationsExpire() {
        candidates(OLD);
        RecoveryTarget bad = new RecoveryTarget("other", "http://other");
        when(events.recoveryTargets(any())).thenReturn(List.of(bad, TARGET));
        when(client.alertSnapshot(eq(bad.prometheusUrl()), any())).thenThrow(new IllegalStateException());
        sample(0, List.of());
        sample(3600, List.of());
        verify(events, never()).resolveIfUnchanged(any(), any(), any());
        sample(3720, List.of());
        verify(events).resolveIfUnchanged(TARGET, OLD, Date.from(NOW.plusSeconds(3720)));
    }
}
