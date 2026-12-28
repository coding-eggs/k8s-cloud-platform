package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.ContainerStatusBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.PodStatusBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder;

import static com.coding.k8sserver.services.GpuValidationJobs.NAMESPACE;

/** 从实际探针模板构造同一尝试的 Job 与 Pod，供判定和数据库归档回归共用。 */
final class GpuValidationProbe {
    static final String UID = "job-uid";
    static final String POD_UID = "pod-uid";
    static final String PODS = "/api/v1/namespaces/" + NAMESPACE + "/pods";
    static final String POD = PODS + "/probe";
    static final String LOG = POD + "/log";
    static final String UUID = "GPU-9df84b01-0000-4111-9000-222222222222";
    static final String VALID = "GPU-PROBE-V1\t" + UUID + "\tNVIDIA GeForce RTX 4090\t24000\t12040\t98176\t590.12";
    final GpuValidationJobs jobs = new GpuValidationJobs();
    final GpuValidationJobDTO request;
    final Job job;
    final Pod pod;
    final String image;
    final String jobPath;

    GpuValidationProbe(GpuValidationJobDTO request, String arch) {
        this.request = request;
        job = jobs.build(request, arch);
        job.getMetadata().setUid(UID);
        job.getMetadata().setResourceVersion("12");
        jobPath = "/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/" + job.getMetadata().getName();
        pod = new PodBuilder().withNewMetadata().withName("probe").withNamespace(NAMESPACE)
                .withResourceVersion("13").withUid(POD_UID).addToLabels("app.kubernetes.io/managed-by", NAMESPACE)
                .addToLabels("batch.kubernetes.io/controller-uid", UID)
                .addNewOwnerReference().withApiVersion("batch/v1").withName(job.getMetadata().getName())
                .withKind("Job").withUid(UID).withController(true).endOwnerReference().endMetadata()
                .withSpec(new PodSpecBuilder(job.getSpec().getTemplate().getSpec()).withNodeName(request.getNodeName()).build())
                .withNewStatus().withPhase("Pending").endStatus().build();
        image = pod.getSpec().getContainers().getFirst().getImage();
    }

    /** 终止消息模拟 CUDA 探针写入的七个字段，与 Pod 日志分别提供。 */
    void terminate(int code, String message) {
        job.setStatus(new JobStatusBuilder().withStartTime("2026-12-10T00:00:00Z")
                .addNewCondition().withType(code == 0 ? "Complete" : "Failed").withStatus("True")
                .withReason(code == 0 ? "CompletionsReached" : "BackoffLimitExceeded").endCondition().build());
        pod.setStatus(new PodStatusBuilder().withPhase(code == 0 ? "Succeeded" : "Failed")
                .addNewContainerStatus().withName("cuda").withImageID(image).withNewState()
                .withNewTerminated().withExitCode(code).withMessage(message).withFinishedAt("2026-12-10T00:01:00Z")
                .endTerminated().endState().endContainerStatus().build());
    }

    void waiting(String reason, String detail) {
        ContainerStatus status = new ContainerStatusBuilder().withName("cuda").withNewState()
                .withNewWaiting().withReason(reason).withMessage(detail).endWaiting().endState().build();
        pod.setStatus(new PodStatusBuilder().withPhase("Pending").withContainerStatuses(status).build());
    }

    /** 只有具备实际容器运行状态，才能把已选点的任务展示为运行中。 */
    void running() {
        pod.setStatus(new PodStatusBuilder().withPhase("Running").addNewContainerStatus().withName("cuda")
                .withNewState().withNewRunning().endRunning().endState().endContainerStatus().build());
    }

    void unscheduled(String detail) {
        pod.getSpec().setNodeName(null);
        pod.setStatus(new PodStatusBuilder().withPhase("Pending").addNewCondition()
                .withType("PodScheduled").withStatus("False").withReason("Unschedulable")
                .withMessage(detail).endCondition().build());
    }

    Result evaluate() {
        return jobs.evaluate(request, job, pod, null);
    }

    /** Fabric8 在读日志时还会读取单个 Pod，列表和详情都应指向同一对象。 */
    void publish(KubernetesApiFixture api) {
        api.get(jobPath, job);
        api.get(PODS, new PodListBuilder().withNewMetadata().withResourceVersion("13").endMetadata().withItems(pod).build());
        api.get(POD, pod);
    }
}
