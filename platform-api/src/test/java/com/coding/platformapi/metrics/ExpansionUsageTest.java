package com.coding.platformapi.metrics;

import com.coding.platformapi.metrics.model.PromResult;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import static org.junit.jupiter.api.Assertions.*;

/** 验证不完整观测对统计均值和覆盖率的影响。 */
class ExpansionUsageTest {
    private PromResult<ExpansionUsage.Labels> row(String metric, String pod, String kind, String name, String... points) {
        PromResult<ExpansionUsage.Labels> row = new PromResult<ExpansionUsage.Labels>();
        row.setMetric(new ExpansionUsage.Labels(metric, pod, null, null, kind, name));
        ArrayList<List<String>> samples = new ArrayList<List<String>>();
        for (int i = 0; i < points.length; i += 2) {
            samples.add(List.of(points[i], points[i + 1]));
        }
        row.setValues(samples);
        return row;
    }

    @Test void excludesPartialNamespaceObservationsFromMeanAndCoverage() {
        List<PromResult<ExpansionUsage.Labels>> rows = List.of(
                row("cpu", "api", null, null, "1", "4", "2", "1"),
                row("cpu", "worker", null, null, "1", "6"),
                row("cpuRequest", "worker", null, null, "1", "8", "2", "8"));
        ExpansionUsage.Resource cpu = ExpansionUsage.aggregate(1, 2, 1, rows).cpu();
        assertEquals(1, cpu.samples());
        assertEquals(1, cpu.missingUsage());
        assertEquals(10.0, cpu.mean());
        assertEquals(10.0, cpu.peak());
    }

    @Test void sumsEachTimestampBeforePeakAndKeepsZerosAndPairedSignedGaps() {
        List<PromResult<ExpansionUsage.Labels>> rows = List.of(
            row("cpu", "a", null, null, "1","9","2","0","3","NaN"),
            row("cpu", "b", null, null, "1","0","2","7"),
            row("cpuRequest", "a", null, null, "1","1","3","100"),
            row("cpuRequest", "b", null, null, "1","2","2","9"),
            row("podOwner", "a", "StatefulSet", "api", "1","1","2","1"),
            row("memory", "b", null, null, "1","0"));
        ExpansionUsage.History result = ExpansionUsage.aggregate(1,3,1,rows);
        assertEquals(8.0, result.cpu().mean());
        assertEquals(9.0, result.cpu().peak());
        assertEquals(2, result.cpu().samples());
        assertEquals(-8.0, result.cpu().workloads().getFirst().gap());
        assertEquals("StatefulSet/api", result.cpu().workloads().getFirst().workload());
        assertEquals(2.0, result.cpu().workloads().getLast().gap());
        assertEquals("未归属/b", result.cpu().workloads().getLast().workload());
        assertEquals(0.0, result.memory().mean());
        assertNull(ExpansionUsage.aggregate(1,3,1,List.of()).memory().mean());
    }

    @Test void groupsHistoricalReplicaSetsAndJobsAndRanksOnlyFiveByAbsoluteGap() {
        ArrayList<PromResult<ExpansionUsage.Labels>> rows = new ArrayList<PromResult<ExpansionUsage.Labels>>();
        for (int i = 1; i <= 8; i++) {
            String pod = "pod-" + i;
            rows.add(row("memory", pod, null, null, "1", "0"));
            rows.add(row("memoryRequest", pod, null, null, "1", String.valueOf(i)));
            String kind = i % 2 == 0 ? "ReplicaSet" : "Job";
            String name = "controller-" + i;
            rows.add(row("podOwner", pod, kind, name, "1","1"));
            PromResult<ExpansionUsage.Labels> parent = row("unused", pod, null, null, "1","1");
            parent.setMetric(i % 2 == 0
                    ? new ExpansionUsage.Labels("rsOwner", null, name, null, "Deployment", "web")
                    : new ExpansionUsage.Labels("jobOwner", null, null, name, "CronJob", name));
            rows.add(parent);
        }
        rows.add(row("memory", "unowned", null, null, "1","20"));
        rows.add(row("memoryRequest", "unowned", null, null, "1","1"));
        List<ExpansionUsage.Gap> gaps = ExpansionUsage.aggregate(1,1,1,rows).memory().workloads();
        assertEquals(5, gaps.size());
        assertEquals(List.of("Deployment/web","未归属/unowned","CronJob/controller-7",
                        "CronJob/controller-5","CronJob/controller-3"), gaps.stream().map(ExpansionUsage.Gap::workload).toList());
        assertEquals(20.0, gaps.getFirst().gap());
        assertEquals(-19.0, gaps.get(1).gap());
    }

    @Test void rangeClientRequiresCompleteStoreResultsAndDecodesControllerLabels() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> form = new AtomicReference<String>();
        server.createContext("/api/v1/query_range", exchange -> {
            try (exchange) {
                form.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                byte[] payload = """
                    {"status":"success","data":{"resultType":"matrix","result":[
                    {"metric":{"metric":"podOwner","pod":"a","owner_kind":"Job","owner_name":"j"},"values":[[1,"1"]]}
                    ]}}
                    """.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            }
        });
        server.start();
        try {
            TenantMetricScope scope = Mockito.mock(TenantMetricScope.class);
            Mockito.when(scope.restrict(ArgumentMatchers.anyString())).thenAnswer(i -> i.getArgument(0));
            ThanosQueryClient client =
                    new ThanosQueryClient("http://127.0.0.1:" + server.getAddress().getPort(), scope);
            List<PromResult<ExpansionUsage.Labels>> rows =
                    client.queryCompleteRange("up", 1, 2, 1, ExpansionUsage.Labels.class);
            assertTrue(form.get().contains("partial_response=false"));
            assertTrue(form.get().contains("dedup=true"));
            assertEquals("Job", rows.getFirst().getMetric().ownerKind());
            assertEquals("j", rows.getFirst().getMetric().ownerName());
            assertEquals(List.of("1","1"), rows.getFirst().getValues().getFirst());
        } finally {
            server.stop(0);
        }
    }

    /** 统计范围包含两端，格式错误、非有限值和范围外的样本不影响后续有效观测。 */
    @Test
    void malformedAndOutOfWindowPointsDoNotEndAggregation() {
        ExpansionUsage.Resource cpu = ExpansionUsage.aggregate(1, 2, 1, List.of(
                row("cpu", "api", null, null, "0", "8", "1", "4", "bad", "1", "2", "NaN", "2", "6", "3", "9")))
                .cpu();
        assertEquals(2, cpu.samples());
        assertEquals(5.0, cpu.mean());
        assertEquals(6.0, cpu.peak());
    }
}
