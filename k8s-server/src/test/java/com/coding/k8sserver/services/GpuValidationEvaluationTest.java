package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static com.coding.k8sserver.services.GpuValidationProbe.LOG;
import static com.coding.k8sserver.services.GpuValidationProbe.UID;
import static com.coding.k8sserver.services.GpuValidationProbe.UUID;
import static com.coding.k8sserver.services.GpuValidationProbe.VALID;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 固定 GPU 验收判定优先级、证据格式和对外诊断边界。 */
class GpuValidationEvaluationTest {
    private static final String PRIVATE = "simulated-internal-detail";
    private final GpuValidationJobDTO request = GpuValidationJobsTest.request();
    private final GpuValidationProbe probe = new GpuValidationProbe(request, "amd64");

    /** 两种架构均须核对真实镜像，终止消息允许探针自身写出的结尾换行。 */
    @ParameterizedTest
    @ValueSource(strings = {"amd64", "arm64"})
    void retainsCompleteValidatedEvidence(String arch) {
        GpuValidationProbe sample = new GpuValidationProbe(request, arch);
        sample.terminate(0, VALID + "\n");
        Result result = sample.evaluate();
        assertThat(result.getStatus()).isEqualTo("PASSED");
        assertThat(result.getImageDigest()).isEqualTo(sample.image.substring(sample.image.indexOf('@') + 1));
        assertThat(result.getGpuUuid()).isEqualTo(UUID);
        assertThat(result.getProduct()).isEqualTo("NVIDIA GeForce RTX 4090");
        assertThat(result.getDriverVersion()).isEqualTo("590.12");
        assertThat(result.getCudaVersion()).isEqualTo("12040");
        assertThat(result.getComputation()).contains("98176");
        assertThat(result.getStartedAt()).isEqualTo("2026-12-10T00:00:00Z");
        assertThat(result.getFinishedAt()).isEqualTo("2026-12-10T00:01:00Z");
    }

    /** 结构损坏或占位字段不是计算失败的证据。 */
    @ParameterizedTest
    @CsvSource({"12040,00000", "12040,12041", "12040,0000", "98176,''", "98176,?",
            "98176,9999999999999999999999", "24000,0", "590.12,''", "590.12,0.0",
            "GPU-PROBE-V1,GPU-PROBE-V2", "NVIDIA GeForce RTX 4090,unknown"})
    void rejectsMalformedFields(String field, String invalid) {
        probe.terminate(0, VALID.replace(field, invalid));
        Result result = probe.evaluate();
        assertThat(result.getStatus()).isEqualTo("BLOCKED");
        assertThat(result.getComputation()).isNull();
    }

    /** 占位设备、额外空字段和附加内容都不能作为完整的探针证据。 */
    @Test
    void allZeroDeviceAndAdditionalFieldsCannotPass() {
        probe.terminate(0, VALID.replace(UUID, "GPU-00000000-0000-0000-0000-000000000000"));
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
        probe.terminate(0, VALID + "\t");
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
        probe.terminate(0, VALID + "\t" + PRIVATE);
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
    }

    /** 接近终止消息长度上限的畸形版本串也只能判为证据不完整，不能中断本轮扫描。 */
    @Test
    void longMalformedDriverDoesNotInterruptObservation() {
        probe.terminate(0, VALID.replace("590.12", "590" + ".1".repeat(1800) + "x"));
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
    }

    /** 错误设备和显存不符优先于校验和，只有目标设备返回有效的错误数值才算计算失败。 */
    @Test
    void checksumIsJudgedOnlyForAnIdentifiedTarget() {
        String wrong = VALID.replace("98176", "98175");
        probe.terminate(0, wrong.replace("4090", "3090"));
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
        probe.terminate(0, wrong.replace("24000", "18000"));
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
        probe.terminate(0, wrong);
        assertThat(probe.evaluate().getStatus()).isEqualTo("FAILED");
    }

    /** 保留现有显存容差上下界及取整方式。 */
    @ParameterizedTest
    @CsvSource({"22117,BLOCKED", "22118,PASSED", "24576,PASSED", "24577,BLOCKED"})
    void respectsOriginalMemoryBounds(String mib, String expected) {
        probe.terminate(0, VALID.replace("24000", mib));
        assertThat(probe.evaluate().getStatus()).isEqualTo(expected);
    }

    /** 退出码只能解释来自本次任务、目标节点、预期镜像的终止状态。 */
    @Test
    void exit41RequiresTheObservedImageAndAssignedNode() {
        probe.terminate(41, PRIVATE);
        assertThat(probe.evaluate().getStatus()).isEqualTo("FAILED");
        probe.pod.getStatus().getContainerStatuses().getFirst().setImageID("sha256:" + "f".repeat(64));
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
        probe.pod.getStatus().getContainerStatuses().getFirst().setImageID(null);
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
        probe.terminate(41, PRIVATE);
        probe.pod.getSpec().setNodeName(null);
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
    }

    /** 与原尝试 UID 不符的同名 Job 不能提供验收证据或进入原任务清理流程。 */
    @Test
    void staleJobUidCannotSupplyEvidence() {
        probe.terminate(0, VALID);
        request.setJobUid("replaced");
        Result result = probe.evaluate();
        assertThat(result.getStatus()).isEqualTo("BLOCKED");
        assertThat(result.getJobUid()).isNull();
    }

    /** 调度器会汇总不同节点的错误，同名前缀、其他资源和混合原因不能触发盲目重试。 */
    @ParameterizedTest
    @ValueSource(strings = {"1 Insufficient KEY-extra", "1 Insufficient KEY, 1 Insufficient cpu.",
            "1 Insufficient memory, 1 Insufficient KEY", "1 Insufficient KEY, 1 node(s) had untolerated taint",
            "1 cannot allocate all claims", "1 Insufficient cpu", "1 Insufficient KEY.other"})
    void unrelatedOrAmbiguousSchedulingErrorsStayBlocked(String reason) {
        probe.unscheduled("0/1 nodes are available: " + reason.replace("KEY", request.getResourceKey()));
        assertThat(probe.evaluate().getStatus()).isEqualTo("BLOCKED");
    }

    /** 只允许调度到指定节点，其余节点被亲和性排除不改变该节点缺卡的判断。 */
    @Test
    void exactCapacityShortageStillAllowsTheUsualSchedulerSummary() {
        probe.unscheduled("0/3 nodes are available: 1 Insufficient " + request.getResourceKey()
                + ", 2 node(s) didn't match Pod's node affinity/selector. preemption: 0/3 nodes are available.");
        Result result = probe.evaluate();
        assertThat(result.getStatus()).isEqualTo("WAITING_GPU");
        assertThat(result.getJobUid()).isEqualTo(UID);
    }

    /** 已调度和容器实际开始执行是两个阶段。 */
    @Test
    void scheduledPodDoesNotImplyContainerStarted() {
        assertThat(probe.evaluate().getStatus()).isEqualTo("PENDING");
        probe.waiting("ContainerCreating", PRIVATE);
        assertThat(probe.evaluate().getStatus()).isEqualTo("PENDING");
        probe.waiting("PodInitializing", PRIVATE);
        assertThat(probe.evaluate().getStatus()).isEqualTo("PENDING");
        probe.running();
        assertThat(probe.evaluate().getStatus()).isEqualTo("RUNNING");
    }

    /** Job 终态同步可能晚于容器退出，等待控制器确认，不能据此提前归档或删除。 */
    @Test
    void aTerminatedContainerAloneIsNotAJobConclusion() {
        probe.terminate(41, PRIVATE);
        probe.job.setStatus(null);
        Result result = probe.evaluate();
        assertThat(result.getStatus()).isEqualTo("PENDING");
        assertThat(result.getReason()).doesNotContain(PRIVATE);
    }

    @ParameterizedTest
    @ValueSource(strings = {"RunContainerError", "CreateContainerError", "CreateContainerConfigError",
            "ImagePullBackOff", "ErrImagePull", "InvalidImageName", "CrashLoopBackOff"})
    void definiteStartupErrorsHaveSafeDiagnostics(String reason) {
        probe.waiting(reason, PRIVATE);
        Result result = probe.evaluate();
        assertThat(result.getStatus()).isEqualTo("BLOCKED");
        assertThat(result.getReason()).contains(reason).doesNotContain(PRIVATE);
    }

    @Test
    void rawFailureAndSchedulingDetailsAreNotExposed() {
        probe.unscheduled("0/1 nodes are available: " + PRIVATE);
        assertThat(probe.evaluate().getReason()).isNotBlank().doesNotContain(PRIVATE);
        probe.job.setStatus(new JobStatusBuilder().addNewCondition().withType("Failed").withStatus("True")
                .withReason("DeadlineExceeded").withMessage(PRIVATE).endCondition().build());
        assertThat(probe.evaluate().getReason()).contains("DeadlineExceeded").doesNotContain(PRIVATE);
        probe.job.getStatus().getConditions().getFirst().setReason(PRIVATE);
        assertThat(probe.evaluate().getReason()).isNotBlank().doesNotContain(PRIVATE);
    }

    /** 读取日志失败时仍能取得本次验收的结论和身份，日志恢复后可读回原内容。 */
    @ParameterizedTest
    @ValueSource(ints = {0, 40, 41})
    void unavailableLogPreservesDecisionAndJobIdentity(int exit) throws Exception {
        probe.terminate(exit, exit == 0 ? VALID : PRIVATE);
        String verdict = probe.evaluate().getStatus();
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            probe.publish(api);
            Result missing = probe.jobs.observe(api.client, request);
            assertThat(missing.getStatus()).isEqualTo(verdict);
            assertThat(missing.getJobUid()).isEqualTo(UID);
            assertThat(missing.getPodUid()).isEqualTo(GpuValidationProbe.POD_UID);
            assertThat(missing.isLogPending()).isTrue();
            assertThat(missing.getLog()).isNull();
            api.forbid(LOG);
            Result denied = probe.jobs.observe(api.client, request);
            assertThat(denied.getStatus()).isEqualTo(verdict);
            assertThat(denied.isLogPending()).isTrue();
            assertThat(denied.getLog()).isNull();
            api.get(LOG, "original-output");
            Result restored = probe.jobs.observe(api.client, request);
            assertThat(restored.getLog()).contains("original-output");
            assertThat(restored.isLogPending()).isFalse();
        }
    }

    /** 日志接口只接受名称。列表与按名称读取的 Pod 身份不一致时必须丢弃这次日志。 */
    @Test
    void aReplacementBetweenListingAndReadingCannotSupplyTheArchivedLog() throws Exception {
        probe.terminate(0, VALID);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            probe.publish(api);
            api.get(GpuValidationProbe.POD, new PodBuilder(probe.pod).editMetadata().withUid("replacement").endMetadata().build());
            api.get(LOG, "other-output");
            Result observed = probe.jobs.observe(api.client, request);
            assertThat(observed.getPodUid()).isEqualTo(GpuValidationProbe.POD_UID);
            assertThat(observed.getLog()).isNull();
            assertThat(observed.isLogPending()).isTrue();
        }
    }

    /** 补读前如果已发现原 Pod 被替换，不能继续使用新 Pod 的终止信息或日志。 */
    @Test
    void recoveryRejectsTheReplacementBeforeEvaluatingItsOutput() throws Exception {
        request.setExpectedPodUid("original-pod");
        request.setJobUid(UID);
        probe.terminate(0, VALID);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            probe.publish(api);
            api.get(LOG, "other-output");
            Result observed = probe.jobs.observe(api.client, request);
            assertThat(observed.getStatus()).isEqualTo("BLOCKED");
            assertThat(observed.getJobUid()).isEqualTo(UID);
            assertThat(observed.getGpuUuid()).isNull();
            assertThat(observed.getLog()).isNull();
        }
    }

    /** 已进入前台删除的原 Job 只等待释放，首次请求的拒绝必须传回 Worker，404 可留到下轮复核。 */
    @Test
    void cleanupWaitsForExistingDeletionAndOnlyToleratesNotFound() throws Exception {
        request.setArchived(true);
        request.setJobUid(UID);
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            probe.job.getMetadata().setDeletionTimestamp("2026-12-10T00:02:00Z");
            probe.publish(api);
            assertThat(probe.jobs.cleanup(api.client, request).getStatus()).isEqualTo("CLEANING");
            assertThat(api.written("DELETE", probe.jobPath)).isNull();
            probe.job.getMetadata().setDeletionTimestamp(null);
            probe.publish(api);
            api.write("DELETE", probe.jobPath, 403, Map.of("code", 403));
            assertThatThrownBy(() -> probe.jobs.cleanup(api.client, request)).isInstanceOf(KubernetesClientException.class);
            api.write("DELETE", probe.jobPath, 404, Map.of("code", 404));
            assertThat(probe.jobs.cleanup(api.client, request).getStatus()).isEqualTo("CLEANING");
            assertThat(api.written("DELETE", probe.jobPath)).contains("Foreground", UID, "resourceVersion", "12");
        }
    }
}
