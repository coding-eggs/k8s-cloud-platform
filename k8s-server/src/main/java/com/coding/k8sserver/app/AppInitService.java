package com.coding.k8sserver.app;

import com.coding.k8sserver.services.BusinessPodPolicy;
import com.coding.k8sserver.services.BusinessCredentials;
import com.coding.common.models.app.AppInitRequestDTO;
import com.coding.common.models.app.AppInitResultDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;

/**
 * 跑一次中间件初始化：ConfigMap（脚本正文）+ Job（执行），等它完成并取日志。
 *
 * <p>不使用 Helm release：初始化是一次性动作，跑完就该被 TTL 清掉；用 release 会在集群里留一堆历史。
 */
@Slf4j
@Service
public class AppInitService {

    private static final Duration JOB_TIMEOUT = Duration.ofMinutes(10);
    private static final KubernetesSerialization SERIALIZATION = new KubernetesSerialization();

    private final ManifestApplier manifests;
    private final KubernetesClientFactory clients;
    private final BusinessCredentials credentials;
    private final TenantSchedulingGuard scheduling;

    public AppInitService(ManifestApplier manifests, KubernetesClientFactory clients, TenantSchedulingGuard scheduling, BusinessCredentials credentials) {
        this.credentials = credentials;
        this.scheduling = scheduling;
        this.manifests = manifests;
        this.clients = clients;
    }

    /** 执行依赖初始化并跟踪 Job 结果。 */
    public AppInitResultDTO run(AppInitRequestDTO req) {

        KubernetesClient client = clients.getTenantClient(req.getClusterId(), req.getContext().tenantId());
        // 先解析两份清单。只允许创建新对象，不能覆盖同名任务或其他人的脚本。
        Job spec = SERIALIZATION.convertValue(ManifestApplier.parse(AppInitScripts.jobFor(req)).getFirst(), Job.class);
        ConfigMap script = SERIALIZATION.convertValue(ManifestApplier.parse(AppInitScripts.configMapFor(req)).getFirst(), ConfigMap.class);
        BusinessPodPolicy.enforce(spec.getSpec().getTemplate().getSpec(), req.getNamespace(), client,
                credentials.scope(req.getClusterId(), req.getContext()));
        scheduling.enforce(req.getClusterId(), spec.getSpec().getTemplate().getSpec());
        spec.getSpec().setSuspend(true);
        Job job;
        try {
            job = client.resource(spec).create();
        } catch (RuntimeException e) {
            return failure("初始化任务创建失败", e);
        }

        ConfigMap created = null;
        try {
            String uid = job.getMetadata().getUid();
            script.getMetadata().setOwnerReferences(List.of(new OwnerReferenceBuilder()
                    .withApiVersion("batch/v1").withKind("Job").withName(req.getJobName()).withUid(uid).build()));
            created = client.resource(script).create();
            // 仅启动本次创建的 Job。用 UID 而非 resourceVersion，避免和控制器写入 Suspended 状态冲突。
            client.resource(job).patch(PatchContext.of(PatchType.JSON), """
                    [{"op":"test","path":"/metadata/uid","value":"%s"},
                     {"op":"replace","path":"/spec/suspend","value":false}]""".formatted(uid));
        } catch (RuntimeException e) {
            rollbackSuspended(client, job, created);
            return failure(created == null ? "初始化配置创建失败" : "初始化任务启动失败，请核实执行状态", e);
        }

        HelmResult waited = manifests.waitJob(client, req.getJobName(), req.getNamespace(), JOB_TIMEOUT);
        try {
            String logs = manifests.jobLogs(client, req.getJobName(), req.getNamespace());
            return waited.ok()
                    ? result(true, "初始化完成", logs)
                    : result(false, "初始化失败：" + waited.output(), logs);
        } finally {
            // waitJob 的 -1 表示超时或失联，任务可能还在运行，留给 Job TTL 级联回收。
            if (waited.ok() || waited.exitCode() == 1) {
                deleteScript(client, created);
            }
        }
    }

    private void rollbackSuspended(KubernetesClient client, Job job, ConfigMap script) {
        try {
            // 启动请求可能已生效但响应丢失，先确认同一任务仍暂停，再按版本删除。
            Job current = client.resource(job).get();
            if (current == null || !job.getMetadata().getUid().equals(current.getMetadata().getUid())
                    || !Boolean.TRUE.equals(current.getSpec().getSuspend())) {
                return;
            }
            client.resource(current).lockResourceVersion(current.getMetadata().getResourceVersion()).delete();
            if (script != null) {
                deleteScript(client, script);
            }
        } catch (RuntimeException e) {
            log.warn("初始化任务回收失败 {}/{}，请核实任务状态：{}", job.getMetadata().getNamespace(),
                    job.getMetadata().getName(), e.getClass().getSimpleName());
        }
    }

    private void deleteScript(KubernetesClient client, ConfigMap script) {
        ObjectMeta meta = script.getMetadata();
        try {
            client.resource(script).lockResourceVersion(meta.getResourceVersion()).delete();
        } catch (RuntimeException e) {
            log.warn("初始化配置回收失败 {}/{}，等待 Job 级联回收：{}", meta.getNamespace(), meta.getName(), e.getClass().getSimpleName());
        }
    }

    private static AppInitResultDTO failure(String action, RuntimeException e) {
        // API 错误可能回显 ConfigMap 的脚本正文。
        String reason = e instanceof KubernetesClientException k ? "Kubernetes API " + k.getCode() : e.getClass().getSimpleName();
        return result(false, action + "（" + reason + "）", "");
    }

    private static AppInitResultDTO result(boolean ok, String message, String logs) {
        AppInitResultDTO dto = new AppInitResultDTO();
        dto.setOk(ok);
        dto.setMessage(message);
        dto.setLogTail(logs);
        return dto;
    }
}
