package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.operations.core.DraInventory;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.JobCondition;
import io.fabric8.kubernetes.api.model.batch.v1.JobSpec;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.api.model.scheduling.v1.PriorityClassBuilder;
import io.fabric8.kubernetes.api.model.scheduling.v1.PriorityClassList;
import io.fabric8.kubernetes.api.model.node.v1.RuntimeClass;
import io.fabric8.kubernetes.api.model.node.v1.Scheduling;
import io.fabric8.kubernetes.api.model.scheduling.v1.PriorityClass;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** 管理 GPU 验收 Job 的创建、状态判定和清理。 */
@Service
public class GpuValidationJobs {
    static final String NAMESPACE = "platform-gpu-validation";
    private static final String OWNER = "app.kubernetes.io/managed-by";
    private static final String ATTEMPT = "platform.coding.com/cuda-attempt";
    private static final String TARGET = "platform.coding.com/cuda-target";
    private static final String POD_OWNER = "batch.kubernetes.io/controller-uid";
    private static final String MISSING_CDI_HOOK = "验收容器启动失败，节点找不到 nvidia-cdi-hook。请核对 CDI 配置中的路径与宿主机 Toolkit 安装路径";
    // NVIDIA Docker Hub manifests for cuda:12.4.1-devel-ubuntu22.04, one per Linux architecture.
    private static final Map<String,String> DIGEST = Map.of(
            "amd64","sha256:5645fec64549cc35930eee9d85aafd2b0006c0c3f22632be5a1d85e2604e9749",
            "arm64","sha256:98a50bd4fe14c36ccde1466a8a45d68b7ea74353a85de475e37fa5664beb2b47");
    private static final Map<String,String> CONFIG_DIGEST = Map.of(
            "amd64","sha256:0131784115794405cb36a8068a82d7aea0937196d1d6e844b9dd021252ccf7e4",
            "arm64","sha256:0ecfa54b7f671e84c3404d211f6fb6307cebf3b66a171a33326f846e48f41f8d");
    private static final Pattern UUID = Pattern.compile("GPU-[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private static final String COMMAND = probeCommand();

    /**
     * 核对并准备 GPU 验收任务。
     *
     * @param client 访问目标集群的客户端
     */
    public Result ensure(KubernetesClient client, GpuValidationJobDTO req) {
        Result existing = observe(client, req);
        if (!"ABSENT".equals(existing.getStatus())) {
            return existing;
        }
        if (present(req.getJobUid())) {
            return status(existing, "BLOCKED", "原验收 Job 已消失");
        }
        if (!present(req.getNodeName()) || !present(req.getResourceKey()) || !present(req.getExpectedProduct())) {
            return status(existing, "BLOCKED", "缺少测试节点名称、GPU 资源名或型号。");
        }
        NodeDTO node = new CoreV1NodeConverter().revert(client.nodes().withName(req.getNodeName()).get());
        if (node == null || !"True".equals(node.getStatus()) || Boolean.TRUE.equals(node.getUnschedulable())) {
            return status(existing, "WAITING_GPU", "测试节点当前无法调度 Pod。");
        }
        if (!"linux".equals(node.getOs()) || node.getArch() == null || !DIGEST.containsKey(node.getArch())) {
            return status(existing, "BLOCKED", "当前节点操作系统或架构缺少已核验的 CUDA 镜像");
        }
        DraInventory.populate(client,List.of(node));
        NodeGpuDTO gpu = node.getGpu();
        if (gpu == null || !"WHOLE".equals(gpu.getMode()) || !gpu.getResources().containsKey(req.getResourceKey())
                || !canonical(req.getExpectedProduct()).equals(canonical(gpu.getResources().get(req.getResourceKey()).getProduct()))
                || !node.getLabels().entrySet().containsAll(selectors(req).entrySet())) {
            return status(existing, "BLOCKED", "测试节点的 GPU 数量、型号或调度条件已变化。");
        }
        try {
            DraInventory.ensureClass(client,req.getResourceKey(),gpu.getResources().get(req.getResourceKey()));
            String conflict = ensureInfrastructure(client);
            if (conflict != null) {
                return status(existing, "BLOCKED", conflict);
            }
            Job desired = build(req, node.getArch());
            createIfMissing(() -> client.resource(desired).create());
        } catch (KubernetesClientException e) {
            if (e.getCode() != 400 && e.getCode() != 403 && e.getCode() != 422) {
                throw e;
            }
            return status(existing, "BLOCKED", "Kubernetes 拒绝创建验收资源：" + e.getMessage());
        }
        return observe(client, req);
    }

    /**
     * 读取验收任务的当前状态。
     *
     * @param client 访问目标集群的客户端
     */
    public Result observe(KubernetesClient client, GpuValidationJobDTO req) {
        Result result = base(req);
        Job job = client.batch().v1().jobs().inNamespace(NAMESPACE).withName(result.getJobName()).get();
        if (job == null) {
            return status(result, "ABSENT", "验收 Job 不存在");
        }
        if (!owned(job, req) || (present(req.getJobUid()) && !req.getJobUid().equals(job.getMetadata().getUid()))) {
            return status(result, "BLOCKED", "同名 Job 的身份不符");
        }
        if (verifiedTemplate(req,job) == null) {
            return status(result, "BLOCKED", "原尝试的目标节点或 Job 清单不符");
        }
        result.setJobUid(job.getMetadata().getUid());
        List<Pod> pods = ownedPods(client, result.getJobUid());
        if (pods.size() > 1) {
            return status(result, "BLOCKED", "本次验收创建了多个 Pod，无法确定实际使用的 GPU。");
        }
        Pod pod = pods.isEmpty() ? null : pods.getFirst();
        RuntimeClass runtime = pod != null && present(req.getRuntimeClassName())
                ? client.resources(RuntimeClass.class).withName(req.getRuntimeClassName()).get() : null;
        result = evaluate(req, job, pod, runtime);
        if (pod != null && result.getPodName() != null && !"RUNNING".equals(result.getStatus()) && !"PENDING".equals(result.getStatus())) {
            if ("BLOCKED".equals(result.getStatus()) && Objects.toString(result.getReason(), "").startsWith("BackoffLimitExceeded ")
                    && missingCdiHookEvent(client, pod)) {
                result.setReason(MISSING_CDI_HOOK);
            }
            ContainerStatus c = containerStatus(pod);
            // A pending Pod never opened a log. Finished probes must archive their log before deletion.
            if (c != null && c.getState() != null && c.getState().getTerminated() != null) {
                result.setLog(client.pods().inNamespace(NAMESPACE).withName(pod.getMetadata().getName()).inContainer("cuda").getLog());
            }
        }
        return result;
    }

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
        if (job.getMetadata().getDeletionTimestamp() == null) {
            DeleteOptions options = new DeleteOptionsBuilder().withPropagationPolicy("Foreground").withNewPreconditions()
                    .withUid(uid).withResourceVersion(job.getMetadata().getResourceVersion()).endPreconditions().build();
            String path = "/apis/batch/v1/namespaces/" + NAMESPACE + "/jobs/" + result.getJobName();
            try {
                client.raw(path, "DELETE", options);
            } catch (KubernetesClientException e) {
                // 只容忍目标不存在的情况，其他错误原样抛出。
                if (e.getCode() != 404) {
                    throw e;
                }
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
            return "验收命名空间归属不符";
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
            return "验收 PriorityClass 的归属或非抢占配置不符";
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
        PodTemplateSpec actualTemplate = job.getSpec() == null ? null : job.getSpec().getTemplate();
        PodSpec templateSpec = actualTemplate == null ? null : actualTemplate.getSpec();
        String arch = templateSpec == null ? null : templateSpec.getNodeSelector().get("kubernetes.io/arch");
        if (arch == null || !DIGEST.containsKey(arch) || !owned(job,req) || !base(req).getJobName().equals(job.getMetadata().getName())
                || !NAMESPACE.equals(job.getMetadata().getNamespace()) || !present(job.getMetadata().getUid())
                || !present(req.getNodeName()) || !req.getNodeName().equals(job.getMetadata().getAnnotations().get(TARGET))) {
            return null;
        }
        JobSpec desired = build(req,arch).getSpec();
        if (!Objects.equals(desired.getActiveDeadlineSeconds(),job.getSpec().getActiveDeadlineSeconds())
                || !Objects.equals(0,job.getSpec().getBackoffLimit()) || !Objects.equals(1,job.getSpec().getParallelism())
                || !Objects.equals(1,job.getSpec().getCompletions()) || Boolean.TRUE.equals(job.getSpec().getSuspend())
                || job.getSpec().getTtlSecondsAfterFinished() != null || templateSpec.getNodeName() != null
                || !matchesProbeSpec(desired.getTemplate().getSpec(),templateSpec,null)) {
            return null;
        }
        return desired.getTemplate().getSpec();
    }


    /** 根据验收任务和 Pod 的实际状态判定结果。 */
    Result evaluate(GpuValidationJobDTO req, Job job, Pod pod, RuntimeClass runtime) {
        Result r = base(req);
        PodSpec desired = verifiedTemplate(req,job);
        if (desired == null) {
            return status(r,"BLOCKED","原 Job 的身份、目标节点或探针清单不符");
        }
        r.setJobUid(job.getMetadata().getUid());
        String arch = desired.getNodeSelector().get("kubernetes.io/arch");
        if (pod != null && (!NAMESPACE.equals(pod.getMetadata().getNamespace())
                || !NAMESPACE.equals(pod.getMetadata().getLabels().get(OWNER))
                || pod.getMetadata().getOwnerReferences().stream().noneMatch(o -> Boolean.TRUE.equals(o.getController())
                    && "batch/v1".equals(o.getApiVersion()) && "Job".equals(o.getKind()) && r.getJobUid().equals(o.getUid())
                    && r.getJobName().equals(o.getName()))
                || (present(req.getRuntimeClassName()) && runtime == null)
                || !matchesProbeSpec(desired,pod.getSpec(),runtime))) {
            return status(r,"BLOCKED","实际 Pod 的归属或探针清单不符");
        }
        JobStatus js = job.getStatus();
        if (js != null) {
            r.setStartedAt(js.getStartTime());
            r.setFinishedAt(js.getCompletionTime());
        }
        if (pod != null) {
            r.setPodName(pod.getMetadata().getName());
            r.setNodeName(pod.getSpec().getNodeName());
            if (present(r.getNodeName()) && !r.getNodeName().equals(req.getNodeName())) {
                return status(r, "BLOCKED", "验收 Pod 未在选定的节点上运行。");
            }
        }
        ContainerStatus c = pod == null ? null : containerStatus(pod);
        ContainerState state = c == null ? null : c.getState();
        ContainerStateTerminated terminated = state == null ? null : state.getTerminated();
        ContainerStateWaiting waiting = state == null ? null : state.getWaiting();
        if (terminated != null && terminated.getFinishedAt() != null) {
            r.setFinishedAt(terminated.getFinishedAt());
        }
        JobCondition failed = js == null ? null : js.getConditions().stream()
                .filter(i -> "True".equals(i.getStatus()) && "Failed".equals(i.getType())).findFirst().orElse(null);
        if (failed != null && terminated != null && Objects.equals(terminated.getExitCode(),41)) {
            return status(r, "FAILED", "CUDA 计算执行或逐项数值校验失败");
        }
        // 容器启动失败时 Job 通常只报 BackoffLimitExceeded。只返回固定诊断，不回显运行时参数。
        if ((terminated != null && !Objects.equals(0, terminated.getExitCode()) && missingCdiHook(terminated.getMessage()))
                || (waiting != null && missingCdiHook(waiting.getMessage()))
                || (failed != null && pod != null && pod.getStatus() != null && missingCdiHook(pod.getStatus().getMessage()))) {
            return status(r, "BLOCKED", MISSING_CDI_HOOK);
        }
        if (failed != null) {
            return status(r, "BLOCKED", Objects.toString(failed.getReason(), "JobFailed") + " " + Objects.toString(failed.getMessage(), ""));
        }
        boolean complete = js != null && js.getConditions().stream().anyMatch(i -> "True".equals(i.getStatus()) && "Complete".equals(i.getType()));
        if (complete) {
            if (pod == null || pod.getStatus() == null || !present(r.getNodeName()) || !"Succeeded".equals(pod.getStatus().getPhase())
                    || terminated == null || !Objects.equals(0,terminated.getExitCode())) {
                return status(r, "BLOCKED", "验收任务已结束，但无法确认 Pod 和容器是否正常退出。");
            }
            Container spec =
                    pod.getSpec().getContainers().stream().filter(i -> "cuda".equals(i.getName())).findFirst().orElse(null);
            String digest = DIGEST.get(arch);
            if (digest == null || spec == null || !probeImage(req, arch).equals(spec.getImage())
                    || !matchesImageId(c.getImageID(), arch)) {
                return status(r, "BLOCKED", "实际镜像 ID 与架构对应的固定清单摘要不符");
            }
            r.setImageDigest(digest);
            return evidence(r,req,terminated.getMessage());
        }
        if (pod != null && pod.getStatus() != null) {
            for (PodCondition condition : pod.getStatus().getConditions()) {
                if ("PodScheduled".equals(condition.getType()) && "False".equals(condition.getStatus())
                        && "Unschedulable".equals(condition.getReason())) {
                    String msg = Objects.toString(condition.getMessage(),"调度条件不满足");
                    boolean busy = msg.contains("Insufficient " + req.getResourceKey());
                    return status(r, busy ? "WAITING_GPU" : "BLOCKED", msg);
                }
            }
            if (waiting != null) {
                if (Set.of("ImagePullBackOff","ErrImagePull","CreateContainerConfigError","CreateContainerError","InvalidImageName")
                        .contains(Objects.toString(waiting.getReason(),""))) {
                    return status(r,"BLOCKED", waiting.getReason() + " " + Objects.toString(waiting.getMessage(),""));
                }
            }
        }
        return status(r, pod != null && present(r.getNodeName()) ? "RUNNING" : "PENDING", null);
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
        } catch (KubernetesClientException ignored) {
            // 事件可能已过期或无读取权限，保留原 Job 结论。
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

    /** Allow kube-apiserver defaults while requiring the exact command, devices, environment and security settings. */
    private static boolean matchesProbeSpec(PodSpec desired, PodSpec live, RuntimeClass runtime) {
        if (live == null) {
            return false;
        }
        PodSpec spec = new PodSpecBuilder(live).build();
        if (runtime != null) {
            if (!Objects.equals(desired.getRuntimeClassName(), runtime.getMetadata().getName())) {
                return false;
            }
            if (runtime.getOverhead() != null) {
                if (!Objects.equals(runtime.getOverhead().getPodFixed(), spec.getOverhead())) {
                    return false;
                }
                spec.setOverhead(desired.getOverhead());
            }
            Scheduling scheduling = runtime.getScheduling();
            if (scheduling != null) {
                // Admission intersects selectors. Never erase any part of the Job's original node constraints.
                if (!spec.getNodeSelector().entrySet().containsAll(scheduling.getNodeSelector().entrySet())) {
                    return false;
                }
                scheduling.getNodeSelector().keySet().stream().filter(k -> !desired.getNodeSelector().containsKey(k))
                        .forEach(spec.getNodeSelector()::remove);
                spec.getTolerations().removeIf(t -> scheduling.getTolerations().contains(t) && !desired.getTolerations().contains(t));
            }
        }
        spec.setNodeName(null); // Actual placement is checked separately.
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

    private static Result evidence(Result r, GpuValidationJobDTO req, String message) {
        String[] f = Objects.toString(message, "").strip().split("\\t", -1);
        if (f.length != 7 || !"GPU-PROBE-V1".equals(f[0]) || !UUID.matcher(f[1]).matches()
                || !present(f[2]) || !f[3].matches("[1-9][0-9]{0,7}") || !f[4].matches("[0-9]{4,5}")
                || !f[6].matches("[0-9]+(?:\\.[0-9]+)+")) {
            return status(r, "BLOCKED", "缺少完整的 CUDA 计算结果或 GPU 信息。");
        }
        r.setGpuUuid(f[1]); r.setProduct(f[2]); r.setDriverVersion(f[6]); r.setCudaVersion(f[4]);
        if (!"98176".equals(f[5])) {
            return status(r, "FAILED", "CUDA 数值校验和不符");
        }
        r.setComputation("256 × (3i+1), checksum=98176");
        if (!canonical(f[2]).equals(canonical(req.getExpectedProduct()))) {
            return status(r, "BLOCKED", "实际分配设备的型号与目标规格不符");
        }
        long mib = Long.parseLong(f[3]);
        if (req.getExpectedMemoryGb() != null) {
            long expected = req.getExpectedMemoryGb() * 1024;
            // ECC and driver reservation can reduce the memory exposed to CUDA.
            if (mib > expected || mib < expected * 9 / 10) {
                return status(r, "BLOCKED", "实际设备显存与目标档位不符");
            }
        }
        return status(r, "PASSED", "GPU 已完成 CUDA 计算，结果正确。");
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
