package com.coding.k8sserver.pipeline;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.pipeline.PipelineGitCommit;
import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.common.models.pipeline.PipelineRunSnapshotDTO;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.data.models.system.PlatformPipelineRunLog;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 归档的**落库那一半**。
 *
 * <p>⚠️ 这里**没有任何集群调用**：快照由 k8s-server 抓（watch 是它开的），随回调送过来。
 * 所以本类的桩只有两个 mapper —— 这也正是「platform-api 在归档链里不需要机器身份」的样子。
 */
class PipelineArchiveServiceTest {

    private final PlatformPipelineRunMapper runMapper = mock(PlatformPipelineRunMapper.class);
    private final PlatformPipelineRunLogMapper logMapper = mock(PlatformPipelineRunLogMapper.class);

    private final PipelineArchiveService svc = new PipelineArchiveService(runMapper, logMapper);

    private static PlatformPipelineRun running() {
        PlatformPipelineRun r = new PlatformPipelineRun();
        r.setId("run-1");
        r.setRunName("r1");
        r.setPipelineId("p1");
        r.setClusterId("c1");
        r.setNamespace("ns1");
        r.setStatus("RUNNING");
        return r;
    }

    /** 归档那一刻抓到的对象 YAML —— 它只在那一刻存在（抓完对象就删了） */
    private static final String RUN_YAML = "apiVersion: tekton.dev/v1\nkind: PipelineRun\nmetadata:\n  name: r1\n";

    private static PipelineRunSnapshotDTO snapshot(String status, PipelineRunSnapshotDTO.StepLog... steps) {
        return new PipelineRunSnapshotDTO("c1", "ns1", "r1", status, "reason-x",
                "2026-10-15T10:00:00Z", "2026-10-15T10:03:00Z", List.of(steps), RUN_YAML);
    }

    private static PipelineRunSnapshotDTO.StepLog step(String node, String log, boolean truncated, int size) {
        return new PipelineRunSnapshotDTO.StepLog(node, "SUCCEEDED", log, truncated, size);
    }

    @Test
    void gitResultsOnlyEnrichMatchingSourcesAndPreserveReusedMetadata() {
        PlatformPipelineRun row = running();
        String sha = "a".repeat(40);
        row.setCanvasJson("""
                {"nodes":[{"id":"a","type":"git","config":{"repo":"a.git"}},
                          {"id":"b","type":"git","config":{"repo":"b.git"}},
                          {"id":"c","type":"git","config":{"repo":"c.git"}},
                          {"id":"d","type":"shell","config":{"repo":"d.git"}},
                          {"id":"e","type":"git","config":{"repo":"e.git"}},
                          {"id":"f","type":"git","config":{"repo":"f.git"}}]}""");
        row.setSourceJson("""
                [{"nodeId":"a","repo":"a.git","sha":"%1$s","shortSha":"aaaaaaa","baseKind":"parent"},
                 {"nodeId":"b","repo":"b.git","sha":null,"error":"连接失败","revision":"main"},
                 {"nodeId":"c","repo":"c.git","sha":"%1$s","message":"重试沿用"},
                 {"nodeId":"d","repo":"d.git","sha":"%1$s"},
                 {"nodeId":"e","repo":"e.git","sha":"%1$s"},
                 {"nodeId":"f","repo":"other.git","sha":"%1$s"}]""".formatted(sha));
        when(runMapper.lockForArchive("r1")).thenReturn(row);
        PipelineGitCommit a = new PipelineGitCommit(sha, "标题\n\n第二段");
        PipelineGitCommit b = new PipelineGitCommit("b".repeat(40), "新的提交");
        svc.persist(snapshot("SUCCEEDED",
                new PipelineRunSnapshotDTO.StepLog("a","SUCCEEDED","",false,0,null,a),
                new PipelineRunSnapshotDTO.StepLog("b","SUCCEEDED","",false,0,null,b),
                new PipelineRunSnapshotDTO.StepLog("d","SUCCEEDED","",false,0,null,a),
                new PipelineRunSnapshotDTO.StepLog("e","SUCCEEDED","",false,0,null,b),
                new PipelineRunSnapshotDTO.StepLog("f","SUCCEEDED","",false,0,null,a)));

        JsonNode sources = JsonMapper.builder().build().readTree(row.getSourceJson());
        assertThat(sources.get(0).path("message").asString()).isEqualTo(a.message());
        assertThat(sources.get(0).path("subject").asString()).isEqualTo("标题");
        assertThat(sources.get(0).path("baseKind").asString()).isEqualTo("parent");
        assertThat(sources.get(1).path("sha").asString()).isEqualTo(b.sha());
        assertThat(sources.get(1).path("shortSha").asString()).isEqualTo("bbbbbbb");
        assertThat(sources.get(1).path("revision").asString()).isEqualTo("main");
        assertThat(sources.get(1).has("error")).isFalse();
        assertThat(sources.get(2).path("message").asString()).isEqualTo("重试沿用");
        for (int i = 3; i < 6; i++) {
            assertThat(sources.get(i).has("message")).isFalse();
        }
    }

    @Test
    void malformedPreviewDataCannotPreventArchiving() {
        PlatformPipelineRun row = running();
        row.setCanvasJson("{\"nodes\":[]}");
        row.setSourceJson("[ broken");
        when(runMapper.lockForArchive("r1")).thenReturn(row);
        PipelineGitCommit commit = new PipelineGitCommit("c".repeat(40), "标题");
        svc.persist(snapshot("FAILED", new PipelineRunSnapshotDTO.StepLog("a","SUCCEEDED","",false,0,null,commit)));
        assertThat(row.getSourceJson()).isEqualTo("[ broken");
        assertThat(row.getStatus()).isEqualTo("FAILED");
        verify(runMapper).update(row);
    }

    @Test
    void parallelImageResultsAreArchivedWithTheirOwnNodesAndDigests() {
        when(runMapper.lockForArchive("r1")).thenReturn(running());
        PipelineImageArtifact first = new PipelineImageArtifact("one","r/a:release","sha256:" + "a".repeat(64));
        PipelineImageArtifact second = new PipelineImageArtifact("two","r/b:release","sha256:" + "b".repeat(64));
        svc.persist(snapshot("SUCCEEDED",new PipelineRunSnapshotDTO.StepLog("one","SUCCEEDED","",false,0,first),
                new PipelineRunSnapshotDTO.StepLog("two","SUCCEEDED","",false,0,second)));
        ArgumentCaptor<PlatformPipelineRun> captor = ArgumentCaptor.forClass(PlatformPipelineRun.class);
        verify(runMapper).update(captor.capture());
        PipelineImageArtifact[] actual = JsonMapper.builder().build().readValue(captor.getValue().getArtifactsJson(),
                PipelineImageArtifact[].class);
        assertThat(actual).containsExactly(first, second);
    }

    @Test
    void aTerminatedSnapshotWritesTheLogsThenTheRunStatus() {
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        svc.persist(snapshot("SUCCEEDED", step("clone", "hello", false, 5), step("build", "world", false, 5)));

        InOrder o = inOrder(logMapper, runMapper);
        o.verify(logMapper, Mockito.atLeastOnce()).insert(any());
        o.verify(runMapper).update(any());

        ArgumentCaptor<PlatformPipelineRun> cap = ArgumentCaptor.forClass(PlatformPipelineRun.class);
        verify(runMapper).update(cap.capture());
        assertThat(cap.getValue().getStatus()).isEqualTo("SUCCEEDED");
        assertThat(cap.getValue().getStepsJson()).isEqualTo("clone=SUCCEEDED,build=SUCCEEDED");
        assertThat(cap.getValue().getCompletionTime()).isEqualTo("2026-10-15T10:03:00Z");
    }

    /** 只换 reason 的快照。 */
    private static PipelineRunSnapshotDTO snapshotWithReason(String reason) {
        return new PipelineRunSnapshotDTO("c1", "ns1", "r1", "FAILED", reason,
                "2026-10-15T10:00:00Z", "2026-10-15T10:03:00Z", List.of(), RUN_YAML);
    }

    @Test
    void aFailureReasonLongerThanTheOld255IsStoredWhole() {
        // ⭐ 2026-10-15：reason 现在是**失败节点的原话**（Tekton 的 message 可以很长，
        //    例如 "must specify limits.cpu for: place-scripts,prepare,step-clone; ..." 四段重复），
        //    列的宽度已放大。截断线要跟着列走 —— 否则用户看到的报错又断在半句话上
        //    （真撞到过：结尾是 `limits.memor…`）。
        when(runMapper.lockForArchive("r1")).thenReturn(running());
        String longReason = "failed to create task run pod \"x\": ".repeat(10) + "结尾";

        svc.persist(snapshotWithReason(longReason));

        ArgumentCaptor<PlatformPipelineRun> cap = ArgumentCaptor.forClass(PlatformPipelineRun.class);
        verify(runMapper).update(cap.capture());
        assertThat(cap.getValue().getReason()).isEqualTo(longReason);
    }

    @Test
    void aReasonLongerThanTheColumnIsClippedSoTheArchiveStillLands() {
        // ⚠️ 列不是无限的：超长在 MySQL 严格模式下是 SQLException，而「落库失败 = 对象不删」——
        //    那会让台账一直重试、集群里那条运行永远留着。所以宁可截断。
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        svc.persist(snapshotWithReason("x".repeat(2000)));

        ArgumentCaptor<PlatformPipelineRun> cap = ArgumentCaptor.forClass(PlatformPipelineRun.class);
        verify(runMapper).update(cap.capture());
        assertThat(cap.getValue().getReason()).hasSize(1024).endsWith("…");
    }

    @Test
    void theYamlOfWhatActuallyRanIsStoredWithTheRun() {        // ⭐ 运行详情的 YAML 面板读的就是它。**必须在这一刻写** ——
        // 紧跟着对象就被删了，之后拿画布重渲染只会得到一份当年没跑过的东西
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        svc.persist(snapshot("SUCCEEDED", step("clone", "hello", false, 5)));

        ArgumentCaptor<PlatformPipelineRun> cap = ArgumentCaptor.forClass(PlatformPipelineRun.class);
        verify(runMapper).update(cap.capture());
        assertThat(cap.getValue().getRunYaml()).isEqualTo(RUN_YAML);
    }

    @Test
    void anAlreadyArchivedRunIsNotRewritten() {
        // ⭐ 幂等：重投只写一次。**而且这里返回正常**（不抛）——
        // 调用方据此回 200，k8s-server 才会去删对象；抛了就变成「库写好了但对象永远删不掉」。
        PlatformPipelineRun done = running();
        done.setStatus("SUCCEEDED");
        when(runMapper.lockForArchive("r1")).thenReturn(done);

        svc.persist(snapshot("SUCCEEDED", step("clone", "hello", false, 5)));

        verify(runMapper, never()).update(any());
        verify(logMapper, never()).insert(any());
    }

    @Test
    void aRunThatIsNotOursIsSkippedNotInvented() {
        when(runMapper.lockForArchive("r1")).thenReturn(null);

        svc.persist(snapshot("SUCCEEDED", step("clone", "hello", false, 5)));

        verify(runMapper, never()).update(any());
        verify(logMapper, never()).insert(any());
    }

    @Test
    void aSnapshotThatStillSaysRunningIsRefusedSoItIsNotAcked() {
        // 防御：真到了这里说明对方的判断有误 —— **不 ack**，让它留着对象与 Pod（那份日志还在），
        // 比删掉之后再想找回日志要好
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        assertThatThrownBy(() -> svc.persist(snapshot("RUNNING", step("clone", "x", false, 1))))
                .isInstanceOf(CloudPlatformException.class);

        verify(runMapper, never()).update(any());
    }

    @Test
    void truncationIsCarriedThroughFromTheSnapshot() {
        // 截断是 k8s-server 在 API 侧做的，平台只负责照实记下来
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        svc.persist(snapshot("SUCCEEDED", step("build", "x", true, 2_000_000)));

        ArgumentCaptor<PlatformPipelineRunLog> cap = ArgumentCaptor.forClass(PlatformPipelineRunLog.class);
        verify(logMapper).insert(cap.capture());
        assertThat(cap.getValue().getTruncated()).isEqualTo(1);
        assertThat(cap.getValue().getSizeBytes()).isEqualTo(2_000_000);
    }

    @Test
    void aNodeWithNoLogWritesNoRow() {
        // 「没有日志」与「日志是空的」不是一回事
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        svc.persist(snapshot("FAILED", step("build", "", false, 0)));

        verify(logMapper, never()).insert(any());
        verify(runMapper).update(any());     // 状态与快照照写
    }

    /** 取消路径专用的那次抢抓（spec §4.2）：对象还在跑，快照状态就是 RUNNING。 */
    private static PipelineRunSnapshotDTO grabbed() {
        return snapshot("RUNNING", step("build", "编译到一半的输出", false, 24));
    }

    @Test
    void persistLogsWritesTheGrabbedLogsAndLeavesTheRunRunning() {
        // ⭐ 取消路径：这一刻对象**还在跑**，快照状态就是 RUNNING ——
        //    日志照存，但那行**不能结案**（还没终结，状态/时间/steps_json/YAML 都归后续的终止事件）
        when(runMapper.lockForArchive("r1")).thenReturn(running());

        svc.persistLogs(grabbed());

        ArgumentCaptor<PlatformPipelineRunLog> cap = ArgumentCaptor.forClass(PlatformPipelineRunLog.class);
        verify(logMapper).insert(cap.capture());
        assertThat(cap.getValue().getRunId()).isEqualTo("run-1");
        assertThat(cap.getValue().getNodeName()).isEqualTo("build");
        assertThat(cap.getValue().getContent()).isEqualTo("编译到一半的输出");

        verify(runMapper, never()).update(any());
    }

    @Test
    void persistLogsLeavesAnAlreadyClosedRunAlone() {
        // 抢抓只是「趁着 Pod 还在先存一份」。运行**已经结案**了就不再动它 ——
        // 否则一份还没跑完的日志会盖掉结案时那份完整的（ON DUPLICATE KEY 是无条件覆写）
        PlatformPipelineRun done = running();
        done.setStatus("SUCCEEDED");
        when(runMapper.lockForArchive("r1")).thenReturn(done);

        svc.persistLogs(grabbed());

        verify(logMapper, never()).insert(any());
        verify(runMapper, never()).update(any());
    }

    @Test
    void persistLogsOfARunThatIsNotOursIsSkippedNotInvented() {
        when(runMapper.lockForArchive("r1")).thenReturn(null);

        svc.persistLogs(grabbed());

        verify(logMapper, never()).insert(any());
        verify(runMapper, never()).update(any());
    }

    @Test
    void aRunWhoseObjectVanishedIsClosedAsFailed() {
        // ⭐ 对象已经不在集群里（Tekton 升级/重启把它带走了）—— 没有日志可抓，
        //    但库里那行**必须结案**：否则它永远停在 RUNNING，删除按钮永远不出现。
        //    ⚠️ 不能用 update()：那条语句会把 steps_json / run_yaml 一起写成 null，
        //    真遇到一条归档过又被误判的行就把历史抹了。
        when(runMapper.markLost(any(), any(), any())).thenReturn(1);

        assertThat(svc.markLost("r1")).isTrue();

        ArgumentCaptor<String> reason = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> stamp = ArgumentCaptor.forClass(String.class);
        verify(runMapper).markLost(eq("r1"), reason.capture(), stamp.capture());
        assertThat(reason.getValue()).contains("不在集群");
        // completion_time 与保留清理做**字符串比较** —— 必须与 Tekton 的 RFC3339 同形：
        // 秒级、Z 结尾、不带小数秒
        assertThat(stamp.getValue()).matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z");
    }

    @Test
    void markingAnAlreadyClosedRunLostIsANoOp() {
        // 幂等：重投 / 对账重复调用只生效一次（mapper 的 where 带着 status = 'RUNNING'）
        when(runMapper.markLost(any(), any(), any())).thenReturn(0);

        assertThat(svc.markLost("r1")).isFalse();
    }
}
