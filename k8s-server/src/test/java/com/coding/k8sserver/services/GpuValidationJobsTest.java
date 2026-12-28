package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.ContainerState;
import io.fabric8.kubernetes.api.model.ContainerStateTerminated;
import io.fabric8.kubernetes.api.model.ContainerStateWaitingBuilder;
import io.fabric8.kubernetes.api.model.ContainerStatus;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventBuilder;
import io.fabric8.kubernetes.api.model.EventListBuilder;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.PodSecurityContext;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodStatusBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.Toleration;
import io.fabric8.kubernetes.api.model.TolerationBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatusBuilder;
import io.fabric8.kubernetes.api.model.node.v1.RuntimeClass;
import io.fabric8.kubernetes.api.model.node.v1.RuntimeClassBuilder;
import io.fabric8.kubernetes.client.Config;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.Serialization;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** 验证 GPU 验收任务状态及结果判断。 */
class GpuValidationJobsTest {
    static final String KEY = "deviceclass.resource.kubernetes.io/nvidia-geforce-rtx-4090-24gb";
    final GpuValidationJobs jobs = new GpuValidationJobs();

    static GpuValidationJobDTO request() {
        GpuValidationJobDTO r = new GpuValidationJobDTO();
        r.setClusterId("c1"); r.setAttemptKey("attempt-11"); r.setNodeName("worker-2");
        r.setExpectedProduct("NVIDIA-GeForce-RTX-4090"); r.setExpectedMemoryGb(24L);
        r.setResourceKey(KEY); r.setNodeSelector(Map.of("trusted-pool","p1"));
        return r;
    }

    @Test void confinesOneCardToSpecificNodeAndPreservesDefaultScheduler() {
        GpuValidationJobDTO r = request();
        Job job = jobs.build(r, "amd64");
        PodSpec spec = job.getSpec().getTemplate().getSpec();
        Container c = spec.getContainers().getFirst();
        assertThat(spec.getNodeName()).isNull();
        assertThat(spec.getAffinity().getNodeAffinity().getRequiredDuringSchedulingIgnoredDuringExecution()
                .getNodeSelectorTerms().getFirst().getMatchFields().getFirst().getValues()).containsExactly("worker-2");
        assertThat(spec.getNodeSelector()).containsEntry("trusted-pool","p1").containsEntry("kubernetes.io/arch","amd64");
        assertThat(spec.getPreemptionPolicy()).isEqualTo("Never");
        assertThat(spec.getTolerations()).extracting(Toleration::getKey).containsOnly("nvidia.com/gpu");
        assertThat(spec.getAutomountServiceAccountToken()).isFalse();
        assertThat(spec.getSecurityContext().getRunAsUser()).isEqualTo(65532L);
        assertThat(spec.getSecurityContext().getRunAsGroup()).isEqualTo(65532L);
        assertThat(spec.getSecurityContext().getFsGroup()).isEqualTo(65532L);
        assertThat(c.getSecurityContext().getRunAsUser()).isEqualTo(spec.getSecurityContext().getRunAsUser());
        assertThat(c.getSecurityContext().getAllowPrivilegeEscalation()).isFalse();
        assertThat(c.getResources().getRequests().get(KEY).getAmount()).isEqualTo("1");
        assertThat(c.getResources().getLimits().get(KEY).getAmount()).isEqualTo("1");
        assertThat(c.getImage()).matches(".*@sha256:[a-f0-9]{64}");
        assertThat(c.getImage()).isNotEqualTo(jobs.build(r, "arm64").getSpec().getTemplate().getSpec().getContainers().getFirst().getImage());
        assertThat(job.getSpec().getTtlSecondsAfterFinished()).isNull();
    }

    @Test void cleanRequiresArchivedEvidenceAndOriginalUid() {
        KubernetesClient client = mock(KubernetesClient.class);
        GpuValidationJobDTO r = request();
        assertThatThrownBy(() -> jobs.cleanup(client, r)).isInstanceOf(IllegalArgumentException.class);
        r.setArchived(true);
        assertThatThrownBy(() -> jobs.cleanup(client, r)).isInstanceOf(IllegalArgumentException.class);
        verifyNoInteractions(client);
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "harbor.example/project/docker.io/nvidia/cuda")
    void successRequiresJointJobPodNodeImageAndComputationEvidence(String mirror) {
        GpuValidationJobDTO r = request();
        r.setCudaRepository(mirror);
        Job job = jobs.build(r,"amd64");
        job.getMetadata().setUid("uid-a");
        job.setStatus(new JobStatusBuilder().addNewCondition().withType("Complete").withStatus("True").endCondition().build());
        String image = job.getSpec().getTemplate().getSpec().getContainers().getFirst().getImage();
        assertThat(image).startsWith((mirror == null ? "docker.io/nvidia/cuda" : r.getCudaRepository()) + "@sha256:");
        Pod p = new PodBuilder().withNewMetadata().withName("pod-a").withNamespace("platform-gpu-validation").addToLabels("app.kubernetes.io/managed-by","platform-gpu-validation").addNewOwnerReference()
                .withApiVersion("batch/v1").withName(job.getMetadata().getName()).withKind("Job").withUid("uid-a").withController(true).endOwnerReference().endMetadata()
                .withSpec(job.getSpec().getTemplate().getSpec()).withNewStatus().withPhase("Succeeded")
                .addNewContainerStatus().withName("cuda").withImageID(image).withNewState()
                .withNewTerminated().withExitCode(0).withFinishedAt("2026-12-10T00:01:00Z").endTerminated().endState()
                .endContainerStatus().endStatus().build();
        p.getSpec().setNodeName("worker-2");
        ContainerStateTerminated terminated =
                p.getStatus().getContainerStatuses().getFirst().getState().getTerminated();
        String evidence =
                "GPU-PROBE-V1\tGPU-9df84b01-0000-4111-9000-222222222222\tNVIDIA GeForce RTX 4090\t24000\t12040\t98176\t570.11";
        terminated.setMessage(evidence);
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("PASSED");
        Pod modifiedPod = new PodBuilder(p).build();
        modifiedPod.getSpec().getSecurityContext().setRunAsUser(null);
        assertThat(jobs.evaluate(r, job, modifiedPod, null).getStatus()).isEqualTo("BLOCKED");
        ContainerStatus cs = p.getStatus().getContainerStatuses().getFirst();
        cs.setImageID("docker://sha256:0131784115794405cb36a8068a82d7aea0937196d1d6e844b9dd021252ccf7e4");
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("PASSED");
        cs.setImageID(image);
        List<String> real = p.getSpec().getContainers().getFirst().getCommand();
        p.getSpec().getContainers().getFirst().setCommand(List.of("echo","fake"));
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("BLOCKED");
        p.getSpec().getContainers().getFirst().setCommand(real);
        p.getMetadata().getOwnerReferences().getFirst().setUid("other");
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("BLOCKED");
        p.getMetadata().getOwnerReferences().getFirst().setUid("uid-a");
        terminated.setMessage(evidence.replace("98176","98175"));
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isNotEqualTo("PASSED");
        terminated.setMessage(evidence.replace("4090","3090"));
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("BLOCKED");
        terminated.setMessage(evidence);
        p.getSpec().setNodeName("another-node");
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("BLOCKED");
        p.getSpec().setNodeName("worker-2");
        p.getStatus().getContainerStatuses().getFirst().setImageID("docker.io/foreign@sha256:" + "1".repeat(64));
        assertThat(jobs.evaluate(r,job,p,null).getStatus()).isEqualTo("BLOCKED");
    }

    @Test void missingCdiHookExplainsStartupBlockWithoutExposingRuntimeDetails() {
        GpuValidationJobDTO req = request();
        Job job = jobs.build(req, "amd64");
        job.getMetadata().setUid("uid-a");
        job.setStatus(new JobStatusBuilder().addNewCondition().withType("Failed").withStatus("True")
                .withReason("BackoffLimitExceeded").endCondition().build());
        String message = "error running createContainer hook #0: fork/exec /usr/local/nvidia/toolkit/nvidia-cdi-hook: "
                + "no such file or directory, token=private";
        Pod pod = new PodBuilder().withNewMetadata().withName("pod-a").withNamespace("platform-gpu-validation")
                .addToLabels("app.kubernetes.io/managed-by", "platform-gpu-validation").addNewOwnerReference()
                .withApiVersion("batch/v1").withName(job.getMetadata().getName()).withKind("Job")
                .withUid("uid-a").withController(true).endOwnerReference().endMetadata()
                .withSpec(job.getSpec().getTemplate().getSpec()).withNewStatus().withPhase("Failed")
                .addNewContainerStatus().withName("cuda")
                .withImageID(job.getSpec().getTemplate().getSpec().getContainers().getFirst().getImage())
                .withNewState().withNewTerminated().withExitCode(128)
                .withReason("StartError").withMessage(message).endTerminated().endState()
                .endContainerStatus().endStatus().build();
        pod.getSpec().setNodeName("worker-2");
        GpuValidationJobDTO.Result result = jobs.evaluate(req, job, pod, null);
        assertThat(result.getStatus()).isEqualTo("BLOCKED");
        assertThat(result.getReason()).contains("nvidia-cdi-hook", "Toolkit").doesNotContain("private", "BackoffLimitExceeded");
        ContainerState state = pod.getStatus().getContainerStatuses().getFirst().getState();
        // 实际镜像与目标节点均已确认时，计算失败优先于同时出现的 CDI 提示。
        state.getTerminated().setExitCode(41);
        assertThat(jobs.evaluate(req, job, pod, null).getStatus()).isEqualTo("FAILED");
        state.getTerminated().setExitCode(128);
        state.getTerminated().setMessage("fork/exec /other: no such file or directory");
        assertThat(jobs.evaluate(req, job, pod, null).getReason()).contains("BackoffLimitExceeded");
        pod.getStatus().setMessage(message);
        assertThat(jobs.evaluate(req, job, pod, null).getReason()).isEqualTo(result.getReason());
        pod.getStatus().setMessage(null);
        job.setStatus(null);
        pod.getStatus().setPhase("Pending");
        state.setTerminated(null);
        state.setWaiting(new ContainerStateWaitingBuilder().withReason("RunContainerError").withMessage(message).build());
        assertThat(jobs.evaluate(req, job, pod, null).getReason()).isEqualTo(result.getReason());
    }

    @Test void backoffOnlyUsesMatchingPodFailureEventsAndToleratesDeniedReads() throws Exception {
        GpuValidationJobDTO req = request();
        Job job = jobs.build(req, "amd64");
        job.getMetadata().setUid("job-a");
        job.setStatus(new JobStatusBuilder().addNewCondition().withType("Failed").withStatus("True")
                .withReason("BackoffLimitExceeded").endCondition().build());
        String ns = GpuValidationJobs.NAMESPACE;
        Pod pod = new PodBuilder().withNewMetadata().withName("pod-a").withNamespace(ns).withUid("pod-uid")
                .addToLabels("app.kubernetes.io/managed-by", ns).addNewOwnerReference().withApiVersion("batch/v1")
                .withKind("Job").withName(job.getMetadata().getName()).withUid("job-a").withController(true)
                .endOwnerReference().endMetadata().withSpec(job.getSpec().getTemplate().getSpec())
                .withNewStatus().withPhase("Failed").endStatus().build();
        pod.getSpec().setNodeName("worker-2");
        Event event = new EventBuilder().withNewMetadata().withNamespace(ns).endMetadata()
                .withNewInvolvedObject().withKind("Pod").withNamespace(ns).withUid("pod-uid").withName("pod-a")
                .endInvolvedObject().withType("Warning").withReason("Failed")
                .withMessage("fork/exec /usr/local/nvidia/toolkit/nvidia-cdi-hook: no such file or directory, token=private").build();
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            String core = "/api/v1/namespaces/" + ns + "/";
            api.get("/apis/batch/v1/namespaces/" + ns + "/jobs/" + job.getMetadata().getName(), job);
            api.get(core + "pods", new PodListBuilder().withItems(pod).build());
            api.forbid(core + "events");
            assertThat(jobs.observe(api.client, req).getReason()).contains("BackoffLimitExceeded");
            api.get(core + "events", new EventListBuilder().withItems(
                    new EventBuilder(event).editInvolvedObject().withUid("previous").endInvolvedObject().build(),
                    new EventBuilder(event).editInvolvedObject().withNamespace("other").endInvolvedObject().build(),
                    new EventBuilder(event).editMetadata().withNamespace("other").endMetadata().build(),
                    new EventBuilder(event).withReason("Other").build()).build());
            assertThat(jobs.observe(api.client, req).getReason()).contains("BackoffLimitExceeded");
            api.get(core + "events", new EventListBuilder().withItems(event).build());
            GpuValidationJobDTO.Result result = jobs.observe(api.client, req);
            assertThat(result.getStatus()).isEqualTo("BLOCKED");
            assertThat(result.getReason()).contains("nvidia-cdi-hook", "Toolkit").doesNotContain("private", "BackoffLimitExceeded");
        }
    }

    @Test void pendingCapacityRaceRetainsJobUidAndNonGpuSchedulingFailuresRemainBlocked() {
        GpuValidationJobDTO r = request();
        Job job = jobs.build(r,"amd64");
        job.getMetadata().setUid("uid-a");
        Pod pod = new PodBuilder().withNewMetadata().withName("pending").withNamespace("platform-gpu-validation")
                .addToLabels("app.kubernetes.io/managed-by","platform-gpu-validation")
                .addNewOwnerReference().withApiVersion("batch/v1").withName(job.getMetadata().getName())
                .withKind("Job").withUid("uid-a").withController(true).endOwnerReference().endMetadata()
                .withSpec(job.getSpec().getTemplate().getSpec()).withNewStatus().addNewCondition().withType("PodScheduled")
                .withStatus("False").withReason("Unschedulable").withMessage("1 Insufficient " + KEY).endCondition().endStatus().build();
        GpuValidationJobDTO.Result result = jobs.evaluate(r,job,pod,null);
        assertThat(result.getJobUid()).isEqualTo("uid-a");
        assertThat(result.getStatus()).isEqualTo("WAITING_GPU");
        pod.getStatus().getConditions().getFirst().setMessage("1 Insufficient cpu");
        assertThat(jobs.evaluate(r,job,pod,null).getStatus()).isEqualTo("BLOCKED");
        job.setStatus(new JobStatusBuilder().addNewCondition().withType("Failed").withStatus("True")
                .withReason("DeadlineExceeded").endCondition().build());
        assertThat(jobs.evaluate(r,job,pod,null).getReason()).contains("DeadlineExceeded");
    }

    @Test void acceptsOnlyTheSchedulingAndOverheadDeclaredByTheSelectedRuntimeClass() {
        GpuValidationJobDTO req = request();
        req.setRuntimeClassName("nvidia");
        Job job = jobs.build(req,"amd64");
        job.getMetadata().setUid("u");
        Toleration tol =
                new TolerationBuilder().withKey("runtime.node/ready").withOperator("Exists").withEffect("NoSchedule").build();
        RuntimeClass runtime = new RuntimeClassBuilder().withNewMetadata().withName("nvidia").endMetadata().withHandler("nvidia")
                .withNewOverhead().addToPodFixed("cpu",new Quantity("40m")).endOverhead()
                .withNewScheduling().addToNodeSelector("runtime.node/type","nvidia").withTolerations(tol).endScheduling().build();
        Pod pod = new PodBuilder().withNewMetadata().withName("p").withNamespace("platform-gpu-validation")
                .addToLabels("app.kubernetes.io/managed-by","platform-gpu-validation").addNewOwnerReference()
                .withApiVersion("batch/v1").withKind("Job").withController(true).withName(job.getMetadata().getName())
                .withUid("u").endOwnerReference().endMetadata().withSpec(job.getSpec().getTemplate().getSpec()).build();
        PodSpec spec = pod.getSpec();
        spec.setNodeName("worker-2");
        spec.getNodeSelector().put("runtime.node/type","nvidia");
        spec.getTolerations().add(tol);
        spec.setOverhead(Map.of("cpu",new Quantity("40m")));
        // 说明容器确实已启动，避免将只分配了节点的 Pod 当成运行中。
        pod.setStatus(new PodStatusBuilder().withPhase("Running").addNewContainerStatus().withName("cuda")
                .withNewState().withNewRunning().endRunning().endState().endContainerStatus().build());
        assertThat(jobs.evaluate(req,job,pod,runtime).getStatus()).isEqualTo("RUNNING");
        spec.getNodeSelector().remove("trusted-pool");
        assertThat(jobs.evaluate(req,job,pod,runtime).getStatus()).isEqualTo("BLOCKED");
        spec.getNodeSelector().put("trusted-pool","p1");
        spec.getTolerations().add(new TolerationBuilder().withOperator("Exists").build());
        assertThat(jobs.evaluate(req,job,pod,runtime).getStatus()).isEqualTo("BLOCKED");
        spec.getTolerations().removeLast();
        spec.getContainers().getFirst().getResources().getLimits().clear();
        assertThat(jobs.evaluate(req,job,pod,runtime).getStatus()).isEqualTo("BLOCKED");
    }

    /** 核对同一验收尝试的恢复方式以及清理时的 UID 约束。 */
    @Test
    void recoversTheSameAttemptAndUsesUidGuardedForegroundDeletion() throws Exception {
        GpuValidationJobDTO req = request();
        ConcurrentHashMap<String, HasMetadata> objects = new ConcurrentHashMap<String,HasMetadata>();
        CopyOnWriteArrayList<String> requests = new CopyOnWriteArrayList<String>();
        AtomicReference<DeleteOptions> deletion = new AtomicReference<DeleteOptions>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        Node node = new NodeBuilder().withNewMetadata().withName("worker-2").withLabels(Map.of(
                "kubernetes.io/os","linux","trusted-pool","p1","nvidia.com/gpu.sharing-strategy","none",
                "nvidia.com/gpu.product","NVIDIA-GeForce-RTX-4090")).endMetadata().withNewSpec().endSpec()
                .withNewStatus().withNewNodeInfo().withArchitecture("amd64").endNodeInfo()
                .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build();
        objects.put("/api/v1/nodes/worker-2", node);
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String method = exchange.getRequestMethod();
                requests.add(method + " " + path);
                int code = 200;
                Object response;
                if ("POST".equals(method)) {
                    HasMetadata created = (HasMetadata)Serialization.unmarshal(exchange.getRequestBody());
                    created.getMetadata().setUid("uid-" + created.getKind());
                    objects.put(path + "/" + created.getMetadata().getName(), created);
                    response = created; code = 201;
                } else if ("DELETE".equals(method)) {
                    deletion.set(Serialization.unmarshal(exchange.getRequestBody(), DeleteOptions.class));
                    objects.remove(path);
                    response = new StatusBuilder().withStatus("Success").withCode(200).build();
                } else if (path.equals("/apis/resource.k8s.io/v1/resourceslices")) {
                    response = Map.of("apiVersion","resource.k8s.io/v1","kind","ResourceSliceList",
                            "items",List.of(Map.of("metadata",Map.of("name","worker-2"),
                            "spec",Map.of("nodeName","worker-2","driver","gpu.nvidia.com",
                                    "pool",Map.of("name","worker-2","generation",1,"resourceSliceCount",1),
                                    "devices",List.of(Map.of("name","card","attributes",Map.of(
                                            "productName",Map.of("string","NVIDIA-GeForce-RTX-4090"),"type",Map.of("string","gpu")),
                                            "capacity",Map.of("memory",Map.of("value","24Gi"))))))));
                } else if (path.endsWith("/pods")) {
                    response = new PodListBuilder().withItems(List.of()).build();
                } else {
                    response = objects.get(path);
                    if (response == null) {
                        code = 404;
                        response = new StatusBuilder().withReason("NotFound").withStatus("Failure").withCode(404).build();
                    }
                }
                byte[] bytes = Serialization.asJson(response).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.sendResponseHeaders(code,bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        Config cfg = new ConfigBuilder().withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build();
        try (KubernetesClient client = new KubernetesClientBuilder().withConfig(cfg).build()) {
            GpuValidationJobDTO.Result first = jobs.ensure(client, req);
            assertThat(first.getStatus()).isEqualTo("PENDING");
            assertThat(first.getJobUid()).isEqualTo("uid-Job");
            assertThat(jobs.ensure(client,req).getJobUid()).isEqualTo(first.getJobUid());
            assertThat(requests.stream().filter(p -> p.startsWith("POST ") && p.endsWith("/jobs"))).hasSize(1);
            req.setArchived(true);
            req.setJobUid("replaced");
            assertThat(jobs.observe(client,req).getStatus()).isEqualTo("BLOCKED");
            assertThat(jobs.cleanup(client,req).getStatus()).isEqualTo("CLEANED");
            assertThat(deletion.get()).isNull();
            req.setJobUid(first.getJobUid());
            Job ownedJob = (Job)objects.values().stream().filter(item -> item instanceof Job).findFirst().orElseThrow();
            PodSecurityContext security = ownedJob.getSpec().getTemplate().getSpec().getSecurityContext();
            security.setRunAsUser(0L);
            assertThat(jobs.observe(client,req).getJobUid()).isNull();
            assertThat(jobs.cleanup(client,req).getStatus()).isEqualTo("BLOCKED");
            assertThat(deletion.get()).isNull();
            security.setRunAsUser(65532L);
            GpuValidationJobDTO.Result observed = jobs.observe(client, req);
            assertThat(observed.getStatus()).isEqualTo("PENDING");
            assertThat(observed.getJobUid()).isEqualTo("uid-Job");
            ownedJob.getMetadata().getAnnotations().put("platform.coding.com/cuda-target","another-node");
            assertThat(jobs.observe(client,req).getJobUid()).isNull();
            assertThat(jobs.cleanup(client,req).getStatus()).isEqualTo("BLOCKED");
            assertThat(deletion.get()).isNull();
            ownedJob.getMetadata().getAnnotations().put("platform.coding.com/cuda-target","worker-2");
            assertThat(jobs.cleanup(client,req).getStatus()).isEqualTo("CLEANING");
            assertThat(deletion.get().getPreconditions().getUid()).isEqualTo("uid-Job");
            assertThat(deletion.get().getPropagationPolicy()).isEqualTo("Foreground");
            assertThat(jobs.cleanup(client,req).getStatus()).isEqualTo("CLEANED");
        } finally {
            server.stop(0);
        }
    }

    @Test void cleanupNeedsBothTerminalJobAndReleasedPodsToFreeSlot() throws Exception {
        GpuValidationJobDTO req = request();
        req.setJobUid("job-a");
        Job job = jobs.build(req,"amd64");
        job.getMetadata().setUid(req.getJobUid());
        Pod pod = new PodBuilder().withNewMetadata().addNewOwnerReference().withKind("Job")
                .withUid(req.getJobUid()).withController(true).endOwnerReference().endMetadata()
                .withNewStatus().withPhase("Running").endStatus().build();
        String path = "/apis/batch/v1/namespaces/" + GpuValidationJobs.NAMESPACE + "/jobs/" + job.getMetadata().getName();
        String pods = "/api/v1/namespaces/" + GpuValidationJobs.NAMESPACE + "/pods";
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(path,job);
            api.get(pods,new PodListBuilder().build());
            assertThat(jobs.released(api.client,req)).isFalse();
            job.setStatus(new JobStatusBuilder().addNewCondition().withType("Complete").withStatus("True").endCondition().build());
            api.get(path,job);
            api.get(pods,new PodListBuilder().withItems(pod).build());
            assertThat(jobs.released(api.client,req)).isFalse();
            pod.getStatus().setPhase("Succeeded");
            api.get(pods,new PodListBuilder().withItems(pod).build());
            assertThat(jobs.released(api.client,req)).isTrue();
        }
    }
}
