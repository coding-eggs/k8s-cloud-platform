package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.operations.core.DraInventory;
import io.fabric8.kubernetes.api.model.Affinity;
import io.fabric8.kubernetes.api.model.AffinityBuilder;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerBuilder;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStateWaiting;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.NamespaceList;
import io.fabric8.kubernetes.api.model.NodeSelectorRequirement;
import io.fabric8.kubernetes.api.model.NodeSelectorRequirementBuilder;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectReference;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodCondition;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodSpecBuilder;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobCondition;
import io.fabric8.kubernetes.api.model.batch.v1.JobSpec;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.api.model.node.v1.RuntimeClass;
import io.fabric8.kubernetes.api.model.node.v1.Scheduling;
import io.fabric8.kubernetes.api.model.scheduling.v1.PriorityClass;
import io.fabric8.kubernetes.api.model.scheduling.v1.PriorityClassBuilder;
import io.fabric8.kubernetes.api.model.scheduling.v1.PriorityClassList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/** 管理 GPU 验收 Job 的创建、状态判定和清理。 */
@Service
@Slf4j
public class GpuValidationJobs {
    static final String NAMESPACE = "platform-gpu-validation";
    private static final String OWNER = "app.kubernetes.io/managed-by";
    private static final String ATTEMPT = "platform.coding.com/cuda-attempt";
    private static final String TARGET = "platform.coding.com/cuda-target";
    private static final String POD_OWNER = "batch.kubernetes.io/controller-uid";
    // NVIDIA Docker Hub manifests for cuda:12.4.1-devel-ubuntu22.04, one per Linux architecture.
    private static final Map<String,String> DIGEST = Map.of(
            "amd64","sha256:5645fec64549cc35930eee9d85aafd2b0006c0c3f22632be5a1d85e2604e9749",
            "arm64","sha256:98a50bd4fe14c36ccde1466a8a45d68b7ea74353a85de475e37fa5664beb2b47");
    private static final Map<String,String> CONFIG_DIGEST = Map.of(
            "amd64","sha256:0131784115794405cb36a8068a82d7aea0937196d1d6e844b9dd021252ccf7e4",
            "arm64","sha256:0ecfa54b7f671e84c3404d211f6fb6307cebf3b66a171a33326f846e48f41f8d");
    private static final String COMMAND = probeCommand();

    /**
     * 核对并准备 GPU 验收任务。
     *
     * @param client 访问目标集群的客户端
     * @param req 本次尝试已选定的节点、设备规格和镜像仓库
     * @return 原任务或新建任务的当前状态，无法安全创建时返回等待或受阻原因
     */
    public Result ensure(KubernetesClient client, GpuValidationJobDTO req) {
        // 先按稳定身份恢复原任务，只有未绑定 UID 且确认不存在时才允许创建。
        Result existing = observe(client, req);
        if (!"ABSENT".equals(existing.getStatus())) {
            return existing;
        }
        if (present(req.getJobUid())) {
            return status(existing, "BLOCKED", GpuValidationMessages.JOB_MISSING);
        }
        if (!present(req.getNodeName()) || !present(req.getResourceKey()) || !present(req.getExpectedProduct())) {
            return status(existing, "BLOCKED", GpuValidationMessages.MISSING_TARGET);
        }
        NodeDTO node = new CoreV1NodeConverter().revert(client.nodes().withName(req.getNodeName()).get());
        if (node == null || !"True".equals(node.getStatus()) || Boolean.TRUE.equals(node.getUnschedulable())) {
            return status(existing, "WAITING_GPU", GpuValidationMessages.NODE_UNAVAILABLE);
        }
        if (!"linux".equals(node.getOs()) || node.getArch() == null || !DIGEST.containsKey(node.getArch())) {
            return status(existing, "BLOCKED", GpuValidationMessages.UNSUPPORTED_PLATFORM);
        }
        // 用当前节点的设备切片复核选点时保存的型号和资源键。
        DraInventory.populate(client, List.of(node));
        NodeGpuDTO gpu = node.getGpu();
        if (gpu == null || !"WHOLE".equals(gpu.getMode()) || !gpu.getResources().containsKey(req.getResourceKey())
                || !canonical(req.getExpectedProduct()).equals(canonical(gpu.getResources().get(req.getResourceKey()).getProduct()))
                || !node.getLabels().entrySet().containsAll(selectors(req).entrySet())) {
            return status(existing, "BLOCKED", GpuValidationMessages.TARGET_CHANGED);
        }
        try {
            // 只为原目标规格确认 DeviceClass，规格冲突由 Worker 单独处理。
            DraInventory.ensureClass(client, req.getResourceKey(), gpu.getResources().get(req.getResourceKey()));
            // 验收命名空间和非抢占优先级配置不匹配时禁止提交 Job。
            String conflict = ensureInfrastructure(client);
            if (conflict != null) {
                return status(existing, "BLOCKED", conflict);
            }
            // 按目标节点架构选择固定摘要，保持原调度器和单卡请求。
            Job desired = build(req, node.getArch());
            // 同名创建冲突由后续观测核对归属，不能直接当成成功。
            createIfMissing(() -> client.resource(desired).create());
        } catch (KubernetesClientException e) {
            if (e.getCode() != 400 && e.getCode() != 403 && e.getCode() != 422) {
                throw e;
            }
            log.warn("GPU 验收资源创建受阻，尝试={}，HTTP={}", req.getAttemptKey(), e.getCode());
            // 将可识别的资源创建拒绝转换成阻断原因，其他集群异常留给上层处理。
            return status(existing, "BLOCKED", GpuValidationMessages.denied(e.getCode()));
        }
        // 以实际创建的对象为准，记录 Job UID 以便后续恢复和清理。
        return observe(client, req);
    }

    /**
     * 核对本次尝试的身份并读取执行结果。终止日志暂时不可读时保留判定证据，交给调度任务恢复。
     *
     * @param client 访问目标集群的客户端
     * @param req 验收尝试的稳定身份、目标节点和设备规格
     * @return 验收结论及归档所需的信息，日志未就绪时禁止清理
     */
    public Result observe(KubernetesClient client, GpuValidationJobDTO req) {
        Result result = base(req);
        Job job = client.batch().v1().jobs().inNamespace(NAMESPACE).withName(result.getJobName()).get();
        if (job == null) {
            return status(result, "ABSENT", "验收 Job 不存在");
        }
        if (!owned(job, req) || (present(req.getJobUid()) && !req.getJobUid().equals(job.getMetadata().getUid()))) {
            return status(result, "BLOCKED", GpuValidationMessages.WRONG_JOB);
        }
        // 先核对本次尝试的模板再访问 Pod，判定阶段复用这份期望配置。
        PodSpec desired = verifiedTemplate(req, job);
        if (desired == null) {
            return status(result, "BLOCKED", GpuValidationMessages.JOB_SPEC_CHANGED);
        }
        result.setJobUid(job.getMetadata().getUid());
        // 同一 Job 有多个 Pod 时无法确定实际设备，不能任选一个采信。
        List<Pod> pods = ownedPods(client, result.getJobUid());
        if (pods.size() > 1) {
            return status(result, "BLOCKED", GpuValidationMessages.MULTIPLE_PODS);
        }
        Pod pod = pods.isEmpty() ? null : pods.getFirst();
        // 归档重试仅能访问原 Pod 的日志，不能从同一 Job 后来生成的其他 Pod 读取。
        if (present(req.getExpectedPodUid()) && (pod == null || !req.getExpectedPodUid().equals(pod.getMetadata().getUid()))) {
            return status(result, "BLOCKED", GpuValidationMessages.LOG_PENDING);
        }
        // 仅核对指定运行时允许追加的调度与资源开销。
        RuntimeClass runtime = pod != null && present(req.getRuntimeClassName())
                ? client.resources(RuntimeClass.class).withName(req.getRuntimeClassName()).get() : null;
        // 先确定结论，未确认 Pod 身份或尚未结束时不访问日志。
        result = evaluate(req, job, pod, runtime, desired);
        if (result.getPodName() == null || "RUNNING".equals(result.getStatus()) || "PENDING".equals(result.getStatus())) {
            return result;
        }
        // Job 只留下重试次数耗尽的通用诊断时，尝试用相同 UID 的事件补足 CDI 故障原因。
        if (GpuValidationMessages.BACKOFF.equals(result.getReason()) && missingCdiHookEvent(client, pod)) {
            result.setReason(GpuValidationMessages.MISSING_CDI_HOOK);
        }
        ContainerStatus container = containerStatus(pod);
        if (container != null && container.getState() != null && container.getState().getTerminated() != null) {
            // 日志读取故障只影响归档，不能丢失已经验证的 Job 身份和计算结果。
            readTerminatedLog(client, result);
        }
        return result;
    }

    /** 读取失败时保留待归档标记，不能把没有读到日志与成功读取空日志混为一谈。 */
    private static void readTerminatedLog(KubernetesClient client, Result result) {
        result.setLogPending(true);
        if (!present(result.getPodUid())) {
            return;
        }
        try {
            PodResource resource = client.pods().inNamespace(NAMESPACE).withName(result.getPodName());
            String content = resource.inContainer("cuda").getLog();
            // 日志子资源只按名称读取。读完后再核对 UID，避免误收列表查询后同名替换对象的日志。
            Pod current = resource.get();
            if (content == null || current == null || current.getMetadata() == null
                    || !result.getPodUid().equals(current.getMetadata().getUid())) {
                return;
            }
            result.setLog(content);
            result.setLogPending(false);
        } catch (KubernetesClientException unavailable) {
            // Kubernetes 原始响应可能包含镜像地址或运行参数，只记录对象身份和错误码。
            log.warn("GPU 验收日志待恢复，Job UID={}，Pod UID={}，HTTP={}",
                    result.getJobUid(), result.getPodUid(), unavailable.getCode());
        }
    }

    /** 原 Job 必须已终止或消失，并且其所有 Pod 均已终止或消失，才能调度下一组。 */
    boolean released(KubernetesClient client, GpuValidationJobDTO req) {
        if (!present(req.getJobUid())) {
            return false;
        }
        Job job = client.batch().v1().jobs().inNamespace(NAMESPACE).withName(base(req).getJobName()).get();
        if (job != null && req.getJobUid().equals(job.getMetadata().getUid())
                && (job.getStatus() == null || job.getStatus().getConditions().stream().noneMatch(condition ->
                "True".equals(condition.getStatus()) && ("Complete".equals(condition.getType())
                        || "Failed".equals(condition.getType()))))) {
            return false;
        }
        return ownedPods(client, req.getJobUid()).stream().allMatch(pod -> pod.getStatus() != null
                && ("Succeeded".equals(pod.getStatus().getPhase()) || "Failed".equals(pod.getStatus().getPhase())));
    }

    /**
     * 清理验收任务相关资源。
     *
     * @param client 访问目标集群的客户端
     * @param req 已归档的尝试及所绑定的原 Job UID
     * @return 清理进度，身份或清单不符时停止清理
     * @throws IllegalArgumentException 尝试尚未归档或缺少 Job UID
     */
    public Result cleanup(KubernetesClient client, GpuValidationJobDTO req) {
        if (!Boolean.TRUE.equals(req.getArchived()) || !present(req.getJobUid())) {
            throw new IllegalArgumentException("清理需要已归档记录和原 Job UID");
        }
        Result result = base(req);
        String uid = req.getJobUid();
        result.setJobUid(uid);
        Job job = client.batch().v1().jobs().inNamespace(NAMESPACE).withName(result.getJobName()).get();
        if (job == null || !uid.equals(job.getMetadata().getUid())) {
            if (ownedPods(client, uid).isEmpty()) {
                return status(result, "CLEANED", "原 Job 和 Pod 均已释放");
            }
            return status(result, "CLEANING", "等待原 Job 的 Pod 释放");
        }
        if (verifiedTemplate(req,job) == null) {
            return status(result, "BLOCKED", "同名 Job 的身份已改变，清理停止");
        }
        if (job.getMetadata().getDeletionTimestamp() != null) {
            return status(result, "CLEANING", "等待原 Job 与 Pod 删除完成");
        }
        // 同时约束原 UID 和本次核对的版本，前台删除期间仍需等待所属 Pod 释放。
        DeleteOptions options = new DeleteOptionsBuilder().withPropagationPolicy("Foreground").withNewPreconditions()
                .withUid(uid).withResourceVersion(job.getMetadata().getResourceVersion()).endPreconditions().build();
        String path = "/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/" + result.getJobName();
        try {
            client.raw(path, "DELETE", options);
        } catch (KubernetesClientException e) {
            // 404 仍需在下一轮复核原 Pod，其他错误交给 Worker 按原身份重试。
            if (e.getCode() != 404) {
                throw e;
            }
        }
        return status(result, "CLEANING", "等待原 Job 与 Pod 删除完成");
    }

    /** 核对并准备验收任务使用的基础资源。 */
    private static String ensureInfrastructure(KubernetesClient client) {
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = client.namespaces();
        Namespace ns = namespaces.withName(NAMESPACE).get();
        if (ns == null) {
            Namespace desired = new NamespaceBuilder().withNewMetadata().withName(NAMESPACE)
                    .addToLabels(OWNER, NAMESPACE).endMetadata().build();
            createIfMissing(() -> namespaces.resource(desired).create());
            ns = namespaces.withName(NAMESPACE).require();
        }
        if (!NAMESPACE.equals(ns.getMetadata().getLabels().get(OWNER))) {
            return GpuValidationMessages.NAMESPACE_CONFLICT;
        }
        NonNamespaceOperation<PriorityClass, PriorityClassList, Resource<PriorityClass>> classes =
                client.scheduling().v1().priorityClasses();
        PriorityClass pc = classes.withName(NAMESPACE).get();
        if (pc == null) {
            PriorityClass desired = new PriorityClassBuilder().withNewMetadata().withName(NAMESPACE)
                    .addToLabels(OWNER, NAMESPACE).endMetadata().withValue(-100).withGlobalDefault(false)
                    .withPreemptionPolicy("Never").build();
            createIfMissing(() -> classes.resource(desired).create());
            pc = classes.withName(NAMESPACE).require();
        }
        if (!NAMESPACE.equals(pc.getMetadata().getLabels().get(OWNER)) || !"Never".equals(pc.getPreemptionPolicy())
                || !Objects.equals(-100, pc.getValue()) || Boolean.TRUE.equals(pc.getGlobalDefault())) {
            return GpuValidationMessages.PRIORITY_CONFLICT;
        }
        return null;
    }

    private static void createIfMissing(Supplier<?> create) {
        try {
            create.get();
        } catch (KubernetesClientException e) {
            // 仅对资源冲突执行后续处理，不掩盖其他请求错误。
            if (e.getCode() != 409) {
                throw e;
            }
        }
    }

    private static List<Pod> ownedPods(KubernetesClient client, String uid) {
        if (!present(uid)) {
            throw new IllegalStateException("缺少 Job UID");
        }
        return client.pods().inNamespace(NAMESPACE).withLabel(POD_OWNER, uid).list().getItems().stream()
                .filter(p -> p.getMetadata().getOwnerReferences().stream().anyMatch(o -> "Job".equals(o.getKind())
                        && uid.equals(o.getUid()) && Boolean.TRUE.equals(o.getController()))).toList();
    }

    // Existing attempts without a mirror retain their original image for verification and cleanup.
    private static String probeImage(GpuValidationJobDTO req, String arch) {
        return Objects.requireNonNullElse(req.getCudaRepository(), "docker.io/nvidia/cuda") + "@" + DIGEST.get(arch);
    }

    /** 构造在集群中执行设备验收的 Job。 */
    Job build(GpuValidationJobDTO req, String arch) {
        TreeMap<String, String> selectors = new TreeMap<>(selectors(req));
        selectors.put("kubernetes.io/os", "linux");
        selectors.put("kubernetes.io/arch", arch);
        NodeSelectorRequirement pin = new NodeSelectorRequirementBuilder().withKey("metadata.name").withOperator("In")
                .withValues(req.getNodeName()).build();
        Affinity affinity = new AffinityBuilder().withNewNodeAffinity().withNewRequiredDuringSchedulingIgnoredDuringExecution()
                .addNewNodeSelectorTerm().withMatchFields(pin).endNodeSelectorTerm()
                .endRequiredDuringSchedulingIgnoredDuringExecution().endNodeAffinity().build();
        Quantity one = new Quantity("1");
        Container container = new ContainerBuilder().withName("cuda").withImage(probeImage(req, arch))
                .withCommand("/bin/sh", "-ec", COMMAND).withWorkingDir("/tmp").withTerminationMessagePolicy("File")
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(65532L).withPrivileged(false)
                .withReadOnlyRootFilesystem(true).withAllowPrivilegeEscalation(false)
                .withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .addNewVolumeMount().withName("scratch").withMountPath("/tmp").endVolumeMount()
                .addNewEnv().withName("HOME").withValue("/tmp").endEnv()
                .withNewResources().addToRequests(req.getResourceKey(), one).addToLimits(req.getResourceKey(), one)
                .endResources().build();
        PodSpec spec = new PodSpecBuilder().withSchedulerName("default-scheduler").withPriorityClassName(NAMESPACE)
                .withPreemptionPolicy("Never").withRestartPolicy("Never").withAutomountServiceAccountToken(false)
                .withRuntimeClassName(req.getRuntimeClassName()).withNodeSelector(selectors).withAffinity(affinity)
                .withTerminationGracePeriodSeconds(5L)
                // containerd 创建 Pod 沙箱时要求 runAsGroup 与 runAsUser 同时出现在 Pod 级别。
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(65532L).withRunAsGroup(65532L).withFsGroup(65532L)
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewToleration().withKey("nvidia.com/gpu").withOperator("Exists").endToleration()
                .addNewVolume().withName("scratch").withNewEmptyDir().withSizeLimit(new Quantity("256Mi"))
                .endEmptyDir().endVolume().withContainers(container).build();
        return new JobBuilder().withNewMetadata().withNamespace(NAMESPACE).withName(base(req).getJobName())
                .addToLabels(OWNER,NAMESPACE).addToAnnotations(ATTEMPT,req.getAttemptKey())
                .addToAnnotations(TARGET,req.getNodeName()).endMetadata()
                .withNewSpec().withCompletions(1).withParallelism(1).withBackoffLimit(0).withActiveDeadlineSeconds(900L)
                .withNewTemplate().withNewMetadata().addToLabels(OWNER,NAMESPACE).endMetadata().withSpec(spec)
                .endTemplate().endSpec().build();
    }

    private PodSpec verifiedTemplate(GpuValidationJobDTO req, Job job) {
        if (job == null || job.getMetadata() == null || (present(req.getJobUid())
                && !req.getJobUid().equals(job.getMetadata().getUid()))) {
            return null;
        }
        PodTemplateSpec actualTemplate = job.getSpec() == null ? null : job.getSpec().getTemplate();
        PodSpec templateSpec = actualTemplate == null ? null : actualTemplate.getSpec();
        String arch = templateSpec == null ? null : templateSpec.getNodeSelector().get("kubernetes.io/arch");
        if (arch == null || !DIGEST.containsKey(arch) || !owned(job,req) || !base(req).getJobName().equals(job.getMetadata().getName())
                || !NAMESPACE.equals(job.getMetadata().getNamespace()) || !present(job.getMetadata().getUid())
                || !present(req.getNodeName()) || !req.getNodeName().equals(job.getMetadata().getAnnotations().get(TARGET))) {
            return null;
        }
        // 由原始尝试和已核准架构重建模板，拒绝变化的探针、设备请求和清理策略。
        JobSpec desired = build(req, arch).getSpec();
        if (!Objects.equals(desired.getActiveDeadlineSeconds(),job.getSpec().getActiveDeadlineSeconds())
                || !Objects.equals(0,job.getSpec().getBackoffLimit()) || !Objects.equals(1,job.getSpec().getParallelism())
                || !Objects.equals(1,job.getSpec().getCompletions()) || Boolean.TRUE.equals(job.getSpec().getSuspend())
                || job.getSpec().getTtlSecondsAfterFinished() != null || templateSpec.getNodeName() != null
                || !matchesProbeSpec(desired.getTemplate().getSpec(),templateSpec,null)) {
            return null;
        }
        return desired.getTemplate().getSpec();
    }

    /** 直接判定时也核对 Job 身份，与集群观测共用同一套校验。 */
    Result evaluate(GpuValidationJobDTO req, Job job, Pod pod, RuntimeClass runtime) {
        // 直接调用没有经过 observe，需要从原 Job 重新核对受信任的探针模板。
        PodSpec desired = verifiedTemplate(req, job);
        return evaluate(req, job, pod, runtime, desired);
    }

    /** 使用本次观测已核对的模板，依次判定身份、失败、完成和调度中的状态。 */
    private Result evaluate(GpuValidationJobDTO req, Job job, Pod pod, RuntimeClass runtime, PodSpec desired) {
        Result result = base(req);
        if (desired == null) {
            return status(result, "BLOCKED", GpuValidationMessages.UNVERIFIED_JOB);
        }
        result.setJobUid(job.getMetadata().getUid());
        // 没有 Pod 时仍可读取 Job 失败原因。未通过归属检查的 Pod 不得用于读日志。
        if (pod != null && !validPod(result, desired, pod, runtime)) {
            return status(result, "BLOCKED", GpuValidationMessages.UNVERIFIED_POD);
        }
        // 容器的结束时间优先于 Job 的完成时间，实际落点需与选定节点一致。
        ProbeState state = observedState(result, job.getStatus(), pod);
        if (present(result.getNodeName()) && !result.getNodeName().equals(req.getNodeName())) {
            return status(result, "BLOCKED", GpuValidationMessages.WRONG_NODE);
        }
        String arch = desired.getNodeSelector().get("kubernetes.io/arch");
        // 保留退出码 41、CDI 故障和其他 Job 失败的优先级，失败时不再采用成功或调度信号。
        if (state.failure() != null || state.missingHook()) {
            return evaluateFailure(result, state, arch);
        }
        // Job 完成只是第一项条件，实际镜像、设备和数值证据也必须匹配。
        if (state.complete()) {
            return evaluateCompletion(result, req, state, arch);
        }
        // 未结束时区分缺卡、调度限制、容器启动失败与正常等待。
        return evaluatePending(result, req, state);
    }

    /** 对照本次 Job 的控制器身份、RuntimeClass 和探针配置，拒绝混入同名或被修改的 Pod。 */
    private static boolean validPod(Result result, PodSpec desired, Pod pod, RuntimeClass runtime) {
        ObjectMeta metadata = pod.getMetadata();
        if (metadata == null || !NAMESPACE.equals(metadata.getNamespace())
                || !NAMESPACE.equals(metadata.getLabels().get(OWNER))
                || (present(desired.getRuntimeClassName()) && runtime == null)) {
            return false;
        }
        boolean controlled = metadata.getOwnerReferences().stream().anyMatch(owner ->
                Boolean.TRUE.equals(owner.getController()) && "batch/v1".equals(owner.getApiVersion())
                        && "Job".equals(owner.getKind()) && result.getJobUid().equals(owner.getUid())
                        && result.getJobName().equals(owner.getName()));
        // 只容许 API 默认值与指定运行时声明的附加调度约束。
        return controlled && matchesProbeSpec(desired, pod.getSpec(), runtime);
    }

    /**
     * 单次观测中的 Job、Pod 和 CUDA 容器状态。
     *
     * @param failure 生效的 Job 失败条件，未失败时为空
     * @param complete 是否已有生效的 Job 完成条件
     * @param pod 实际 Pod 状态，尚未创建时为空
     * @param container 名称为 cuda 的容器状态
     * @param terminated 已退出容器的终止信息
     * @param waiting 尚未启动的容器等待信息
     */
    private record ProbeState(JobCondition failure, boolean complete, PodStatus pod, ContainerStatus container,
                              ContainerStateTerminated terminated, ContainerStateWaiting waiting) {
        /** CDI 诊断可来自终止或等待信息。仅在 Job 失败时采用 Pod 级错误。 */
        boolean missingHook() {
            return (terminated != null && !Objects.equals(0, terminated.getExitCode())
                    && missingCdiHook(terminated.getMessage()))
                    || (waiting != null && missingCdiHook(waiting.getMessage()))
                    || (failure != null && pod != null && missingCdiHook(pod.getMessage()));
        }

        /** 实际容器必须来自已验证的模板，且镜像 ID 属于对应架构的清单或配置摘要。 */
        boolean trustedExit(Result result, String phase, String arch) {
            return present(result.getNodeName()) && pod != null && phase.equals(pod.getPhase())
                    && terminated != null && matchesImageId(container.getImageID(), arch);
        }
    }

    /** 提取本次观测的业务字段，不能用 Pod 创建时间或调度时间代替计算完成时间。 */
    private static ProbeState observedState(Result result, JobStatus job, Pod pod) {
        if (job != null) {
            result.setStartedAt(job.getStartTime());
            result.setFinishedAt(job.getCompletionTime());
        }
        if (pod != null) {
            result.setPodName(pod.getMetadata().getName());
            result.setPodUid(pod.getMetadata().getUid());
            result.setNodeName(pod.getSpec().getNodeName());
        }
        // 只从探针容器读取退出码、运行状态和终止消息。
        ContainerStatus container = pod == null ? null : containerStatus(pod);
        ContainerState state = container == null ? null : container.getState();
        ContainerStateTerminated terminated = state == null ? null : state.getTerminated();
        if (terminated != null && terminated.getFinishedAt() != null) {
            result.setFinishedAt(terminated.getFinishedAt());
        }
        JobCondition failure = job == null ? null : job.getConditions().stream()
                .filter(c -> "True".equals(c.getStatus()) && "Failed".equals(c.getType())).findFirst().orElse(null);
        boolean complete = job != null && job.getConditions().stream()
                .anyMatch(c -> "True".equals(c.getStatus()) && "Complete".equals(c.getType()));
        return new ProbeState(failure, complete, pod == null ? null : pod.getStatus(), container, terminated,
                state == null ? null : state.getWaiting());
    }

    /** 仅可信探针的 41 代表计算失败，其余运行环境错误均归为验收受阻。 */
    private static Result evaluateFailure(Result result, ProbeState state, String arch) {
        if (state.failure() != null && state.terminated() != null && Objects.equals(41, state.terminated().getExitCode())) {
            // 与成功分支一样，缺少节点、失败终态或镜像证据时不能给出计算结论。
            if (!state.trustedExit(result, "Failed", arch)) {
                return status(result, "BLOCKED", GpuValidationMessages.UNVERIFIED_FAILURE);
            }
            result.setImageDigest(DIGEST.get(arch));
            return status(result, "FAILED", GpuValidationMessages.COMPUTE_FAILED);
        }
        if (state.missingHook()) {
            return status(result, "BLOCKED", GpuValidationMessages.MISSING_CDI_HOOK);
        }
        // Job 的 reason 和 message 来自集群，只展示已知类别的固定提示。
        return status(result, "BLOCKED", GpuValidationMessages.jobFailure(state.failure().getReason()));
    }

    /** 完成态必须同时具备成功退出、受信镜像和有效 CUDA 证据。 */
    private static Result evaluateCompletion(Result result, GpuValidationJobDTO req, ProbeState state, String arch) {
        if (state.terminated() == null || !Objects.equals(0, state.terminated().getExitCode())) {
            return status(result, "BLOCKED", GpuValidationMessages.EXIT_UNCONFIRMED);
        }
        if (!state.trustedExit(result, "Succeeded", arch)) {
            return status(result, "BLOCKED", GpuValidationMessages.UNVERIFIED_SUCCESS);
        }
        result.setImageDigest(DIGEST.get(arch));
        // 探针只在计算完成后写终止消息。先核实设备，再判断校验和是否正确。
        ProbeEvidence evidence = ProbeEvidence.parse(state.terminated().getMessage());
        if (evidence == null) {
            return status(result, "BLOCKED", GpuValidationMessages.INCOMPLETE_EVIDENCE);
        }
        result.setGpuUuid(evidence.gpuUuid());
        result.setProduct(evidence.product());
        result.setDriverVersion(evidence.driverVersion());
        result.setCudaVersion(Integer.toString(evidence.cudaVersion()));
        if (!canonical(evidence.product()).equals(canonical(req.getExpectedProduct()))) {
            return status(result, "BLOCKED", GpuValidationMessages.WRONG_PRODUCT);
        }
        // 驱动和 ECC 占用部分显存，保留原档位 90% 至 100% 的范围与整数取整。
        if (!evidence.matchesMemory(req.getExpectedMemoryGb())) {
            return status(result, "BLOCKED", GpuValidationMessages.WRONG_MEMORY);
        }
        if (evidence.checksum() != 98176) {
            return status(result, "FAILED", GpuValidationMessages.WRONG_CHECKSUM);
        }
        result.setComputation("256 × (3i+1), checksum=98176");
        return status(result, "PASSED", GpuValidationMessages.PASSED);
    }

    /** 未结束时按调度、启动失败、实际运行的顺序判定。 */
    private static Result evaluatePending(Result result, GpuValidationJobDTO req, ProbeState state) {
        PodCondition unscheduled = state.pod() == null ? null : state.pod().getConditions().stream()
                .filter(c -> "PodScheduled".equals(c.getType()) && "False".equals(c.getStatus())
                        && "Unschedulable".equals(c.getReason())).findFirst().orElse(null);
        if (unscheduled != null) {
            // 调度器可能合并多种原因。只对能确认的目标规格容量不足发起自动重试。
            boolean busy = capacityShortage(unscheduled.getMessage(), req);
            return busy ? status(result, "WAITING_GPU", GpuValidationMessages.NO_FREE_GPU)
                    : status(result, "BLOCKED", GpuValidationMessages.UNSCHEDULABLE);
        }
        if (state.waiting() != null) {
            // 拉取中与初始化中继续等待，确定的启动错误直接给出可操作的短提示。
            String startup = GpuValidationMessages.startup(state.waiting().getReason());
            if (startup != null) {
                return status(result, "BLOCKED", startup);
            }
        }
        if (state.terminated() != null) {
            return status(result, "PENDING", GpuValidationMessages.AWAITING_JOB);
        }
        if (present(result.getNodeName()) && state.container() != null && state.container().getState() != null
                && state.container().getState().getRunning() != null) {
            return status(result, "RUNNING", null);
        }
        // 已分配节点的任务等待容器启动，未分配节点的任务继续等待调度。
        return status(result, "PENDING", present(result.getNodeName())
                ? GpuValidationMessages.AWAITING_CONTAINER : GpuValidationMessages.AWAITING_SCHEDULING);
    }

    /** 精确识别调度器汇总中的目标资源。其他节点因固定节点亲和性被排除，不算新的资源冲突。 */
    private static boolean capacityShortage(String message, GpuValidationJobDTO req) {
        if (!present(message) || !present(req.getResourceKey())) {
            return false;
        }
        // 去除节点数量及独立的抢占诊断，保留所有实际调度失败原因逐条核对。
        String summary = message.replaceFirst("^\\s*\\d+/\\d+ nodes? are available:\\s*", "")
                .replaceFirst("(?s)\\.\\s+preemption:.*$", "").replaceFirst("\\.\\s*$", "");
        boolean shortage = false;
        for (String detail : summary.split(",", -1)) {
            String reason = detail.strip().replaceFirst("^\\d+\\s+", "");
            if ("node(s) didn't match Pod's node affinity/selector".equals(reason)) {
                continue;
            }
            // 通用 DRA 分配失败不能单独证明缺卡。原节点本轮可调度而且该规格余量为零才重选。
            if (!("Insufficient " + req.getResourceKey()).equals(reason)
                    && !(req.isTargetBusy() && "cannot allocate all claims".equals(reason))) {
                return false;
            }
            shortage = true;
        }
        return shortage;
    }

    private static boolean missingCdiHook(String message) {
        return message != null && message.contains("/nvidia-cdi-hook: no such file or directory");
    }

    private static boolean missingCdiHookEvent(KubernetesClient client, Pod pod) {
        String uid = pod.getMetadata().getUid();
        if (!present(uid)) {
            return false;
        }
        try {
            List<Event> events = client.v1().events().inNamespace(NAMESPACE).withField("involvedObject.uid", uid)
                    .withField("reason", "Failed").list().getItems();
            return events.stream().anyMatch(event -> {
                ObjectReference ref = event.getInvolvedObject();
                return ref != null && "Pod".equals(ref.getKind()) && uid.equals(ref.getUid())
                        && NAMESPACE.equals(ref.getNamespace()) && pod.getMetadata().getName().equals(ref.getName())
                        && event.getMetadata() != null && NAMESPACE.equals(event.getMetadata().getNamespace())
                        && "Warning".equals(event.getType()) && "Failed".equals(event.getReason())
                        && missingCdiHook(event.getMessage());
            });
        } catch (KubernetesClientException unavailable) {
            // 事件可能已过期或无读取权限，保留原 Job 结论。
            log.debug("GPU 验收事件暂不可读，Pod UID={}，HTTP={}", uid, unavailable.getCode());
            return false;
        }
    }

    private static boolean matchesImageId(String imageId, String arch) {
        if (imageId == null) {
            return false;
        }
        String id = imageId.substring(imageId.lastIndexOf('@') + 1)
                .replaceFirst("^(docker|containerd|cri-o)://", "");
        return DIGEST.get(arch).equals(id) || CONFIG_DIGEST.get(arch).equals(id);
    }

    /** 只还原 API 默认值和受信 RuntimeClass 追加的配置，设备、命令和安全设置必须逐项相同。 */
    private static boolean matchesProbeSpec(PodSpec desired, PodSpec live, RuntimeClass runtime) {
        if (live == null) {
            return false;
        }
        PodSpec spec = new PodSpecBuilder(live).build();
        // 只修改副本，后续节点身份和容器证据仍从真实 Pod 提取。
        if (runtime != null && !normalizeRuntime(desired, spec, runtime)) {
            return false;
        }
        spec.setNodeName(null); // 实际调度落点在模板校验后单独核对。
        if (Objects.equals(-100,spec.getPriority())) {
            spec.setPriority(null);
        }
        if ("ClusterFirst".equals(spec.getDnsPolicy())) {
            spec.setDnsPolicy(null);
        }
        if ("default".equals(spec.getServiceAccount())) {
            spec.setServiceAccount(null);
        }
        if ("default".equals(spec.getServiceAccountName())) {
            spec.setServiceAccountName(null);
        }
        spec.setEnableServiceLinks(null);
        spec.getTolerations().removeIf(t -> "Exists".equals(t.getOperator())
                && (("NoExecute".equals(t.getEffect()) && Set.of("node.kubernetes.io/not-ready","node.kubernetes.io/unreachable")
                        .contains(Objects.toString(t.getKey(),""))) || ("NoSchedule".equals(t.getEffect()) && "nvidia.com/gpu".equals(t.getKey()))));
        for (Container c : spec.getContainers()) {
            if ("IfNotPresent".equals(c.getImagePullPolicy()) || "Always".equals(c.getImagePullPolicy())) {
                c.setImagePullPolicy(null);
            }
            if ("/dev/termination-log".equals(c.getTerminationMessagePath())) {
                c.setTerminationMessagePath(null);
            }
        }
        return desired.equals(spec);
    }

    /** 消除准入阶段由运行时添加的开销和调度约束，保留 Job 自己声明的所有约束。 */
    private static boolean normalizeRuntime(PodSpec desired, PodSpec spec, RuntimeClass runtime) {
        if (runtime.getMetadata() == null || !Objects.equals(desired.getRuntimeClassName(), runtime.getMetadata().getName())) {
            return false;
        }
        if (runtime.getOverhead() != null) {
            if (!Objects.equals(runtime.getOverhead().getPodFixed(), spec.getOverhead())) {
                return false;
            }
            spec.setOverhead(desired.getOverhead());
        }
        Scheduling scheduling = runtime.getScheduling();
        if (scheduling == null) {
            return true;
        }
        if (!spec.getNodeSelector().entrySet().containsAll(scheduling.getNodeSelector().entrySet())) {
            return false;
        }
        scheduling.getNodeSelector().keySet().stream().filter(k -> !desired.getNodeSelector().containsKey(k))
                .forEach(spec.getNodeSelector()::remove);
        spec.getTolerations().removeIf(t -> scheduling.getTolerations().contains(t) && !desired.getTolerations().contains(t));
        return true;
    }

    /**
     * 探针终止消息中的设备和计算证据。版本标识、分隔符和字段顺序由 probe.cu 及启动命令约定。
     *
     * @param gpuUuid 实际可见的整卡 UUID
     * @param product CUDA 报告的设备型号
     * @param memoryMiB CUDA 报告的设备总显存，单位 MiB
     * @param cudaVersion CUDA 运行时返回的版本整数
     * @param checksum 逐项计算后的数值总和
     * @param driverVersion 按设备 UUID 查询到的驱动版本
     */
    private record ProbeEvidence(String gpuUuid, String product, long memoryMiB, int cudaVersion,
                                 int checksum, String driverVersion) {
        private static final String EMPTY_UUID = "GPU-00000000-0000-0000-0000-000000000000";
        // CUDA 版本为主版本 × 1000 加次版本 × 10。数值限制长度后再转换，不能让异常数据中断轮询。
        private static final Pattern OUTPUT = Pattern.compile("GPU-PROBE-V1\\t"
                + "(?<uuid>GPU-[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12})\\t"
                + "(?<product>[^\\t\\r\\n]+)\\t(?<memory>[1-9][0-9]{0,7})\\t"
                + "(?<cuda>[1-9][0-9]{2,3}0)\\t(?<checksum>0|[1-9][0-9]{0,8})\\t"
                // 每段驱动版本从点号开始，整段匹配后无需回溯，避免畸形长版本串耗尽调用栈。
                + "(?<driver>[1-9][0-9]*(?:\\.[0-9]+)++)\\r?\\n?");

        /** 只允许单行完整输出，不能用 trim 消掉缺失字段或额外的制表符。 */
        static ProbeEvidence parse(String message) {
            Matcher fields = OUTPUT.matcher(Objects.toString(message, ""));
            if (!fields.matches() || EMPTY_UUID.equals(fields.group("uuid")) || fields.group("product").isBlank()) {
                return null;
            }
            return new ProbeEvidence(fields.group("uuid"), fields.group("product"), Long.parseLong(fields.group("memory")),
                    Integer.parseInt(fields.group("cuda")), Integer.parseInt(fields.group("checksum")), fields.group("driver"));
        }

        boolean matchesMemory(Long expectedGb) {
            if (expectedGb == null) {
                return true;
            }
            long expected = expectedGb * 1024;
            return memoryMiB <= expected && memoryMiB >= expected * 9 / 10;
        }
    }

    private static String canonical(String name) {
        return Objects.toString(name, "").toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]","").replaceFirst("^nvidia","");
    }

    private static ContainerStatus containerStatus(Pod pod) {
        return pod.getStatus() == null ? null : pod.getStatus().getContainerStatuses().stream()
                .filter(c -> "cuda".equals(c.getName())).findFirst().orElse(null);
    }

    private static Map<String,String> selectors(GpuValidationJobDTO req) {
        return req.getNodeSelector() == null ? Map.of() : req.getNodeSelector();
    }

    private static boolean owned(Job job, GpuValidationJobDTO req) {
        return NAMESPACE.equals(job.getMetadata().getLabels().get(OWNER))
                && req.getAttemptKey().equals(job.getMetadata().getAnnotations().get(ATTEMPT));
    }

    private static Result base(GpuValidationJobDTO req) {
        if (!present(req.getAttemptKey()) || !present(req.getClusterId())) {
            throw new IllegalArgumentException("缺少集群或验收尝试标识");
        }
        Result r = new Result();
        r.setNamespace(NAMESPACE);
        try {
            byte[] identity = (req.getClusterId() + "\n" + req.getAttemptKey()).getBytes(StandardCharsets.UTF_8);
            r.setJobName("cuda-" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(identity),0,20));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
        return r;
    }

    private static Result status(Result r, String status, String reason) {
        r.setStatus(status);
        r.setReason(reason);
        return r;
    }

    private static boolean present(String value) { return value != null && !value.isBlank(); }

    private static String probeCommand() {
        try (InputStream in = GpuValidationJobs.class.getResourceAsStream("/gpu-validation/probe.cu")) {
            if (in == null) {
                throw new IllegalStateException("缺少 CUDA 探针程序");
            }
            String source = new String(in.readAllBytes(), StandardCharsets.UTF_8).replace("\r\n", "\n");
            // PTX is JIT compiled by the target driver, including on architectures newer than CUDA 12.4.
            return "cat > /tmp/probe.cu <<'CUDA_SOURCE'\n" + source + "\nCUDA_SOURCE\n"
                    + "nvcc -arch=compute_52 -code=compute_52 /tmp/probe.cu -o /tmp/probe\n"
                    + "evidence=$(/tmp/probe)\n"
                    + "uuid=$(printf '%s\\n' \"$evidence\" | cut -f2)\n"
                    + "driver=$(nvidia-smi -i \"$uuid\" --query-gpu=driver_version --format=csv,noheader,nounits)\n"
                    + "printf '%s\\t%s\\n' \"$evidence\" \"$driver\" > /dev/termination-log\ncat /dev/termination-log\n";
        } catch (IOException ex) {
            throw new IllegalStateException("读取 CUDA 探针失败", ex);
        }
    }
}
