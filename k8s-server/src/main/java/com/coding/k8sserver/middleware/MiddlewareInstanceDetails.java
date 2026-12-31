package com.coding.k8sserver.middleware;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.k8score.util.KubernetesRejection;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 汇总实例关联的资源，保留各区块独立的读取失败提示。 */
@Slf4j
final class MiddlewareInstanceDetails {
    private MiddlewareInstanceDetails() {
    }

    /** PVC 查找延迟到对应的读取块，防止单项资源不可读时丢失整页详情。 */
    static MiddlewareInstanceLiveDTO read(KubernetesClient client, MiddlewareDetailRequestDTO req,
                                          MiddlewareInstanceLiveDTO out, String selector,
                                          Supplier<List<PersistentVolumeClaim>> claims, String fixedService) {
        List<String> warnings = out.getWarnings();
        // Pod 使用与状态查询相同的选择器，不依赖关联卷和工作负载是否可读。
        block(warnings, "Pod", () -> out.setPods(client.pods().inNamespace(req.getNamespace())
                .withLabelSelector(selector)
                .list().getItems().stream().map(MiddlewareInstanceDetails::toPodView).toList()));

        // Operator 按标签查卷，Nacos 按 Chart 卷名规则筛选。
        block(warnings, "PVC", () -> {
            List<PersistentVolumeClaim> pvcs = claims.get();
            out.setPvcs(pvcs.stream().map(MiddlewareInstanceDetails::toPvcView).toList());
        });

        // 沿用原来的服务名前缀匹配，额外保留 Chart 的固定服务名。
        block(warnings, "Service", () -> {
            String prefix = req.getName();
            out.setServices(client.services().inNamespace(req.getNamespace()).list().getItems().stream()
                    .filter(s -> s.getMetadata() != null && s.getMetadata().getName() != null)
                    .filter(s -> s.getMetadata().getName().startsWith(prefix)
                            || s.getMetadata().getName().equals(fixedService))
                    .map(MiddlewareInstanceDetails::toServiceView).toList());
        });

        // 两类工作负载共用同一块读取结果，按属主、标签或名称判断归属。
        block(warnings, "工作负载", () -> {
            List<MiddlewareInstanceLiveDTO.WorkloadView> workloads = new ArrayList<>();
            client.apps().deployments().inNamespace(req.getNamespace()).list().getItems().stream()
                    .filter(d -> belongsToInstance(d.getMetadata(), req.getName(), req.getInstanceId()))
                    .forEach(d -> workloads.add(workloadView("Deployment", d.getMetadata(),
                            d.getSpec() == null ? null : d.getSpec().getReplicas(),
                            d.getStatus() == null ? null : d.getStatus().getReadyReplicas(),
                            d.getSpec() == null || d.getSpec().getTemplate() == null
                                    ? null : d.getSpec().getTemplate().getSpec())));
            client.apps().statefulSets().inNamespace(req.getNamespace()).list().getItems().stream()
                    .filter(s -> belongsToInstance(s.getMetadata(), req.getName(), req.getInstanceId()))
                    .forEach(s -> workloads.add(workloadView("StatefulSet", s.getMetadata(),
                            s.getSpec() == null ? null : s.getSpec().getReplicas(),
                            s.getStatus() == null ? null : s.getStatus().getReadyReplicas(),
                            s.getSpec() == null || s.getSpec().getTemplate() == null
                                    ? null : s.getSpec().getTemplate().getSpec())));
            out.setWorkloads(workloads);
        });

        // 只展示关联 Secret 的元数据和键名，不返回键值。
        block(warnings, "Secret", () -> out.setSecrets(
                client.secrets().inNamespace(req.getNamespace()).list().getItems().stream()
                        .filter(s -> belongsToInstance(s.getMetadata(), req.getName(), req.getInstanceId()))
                        .map(MiddlewareInstanceDetails::toSecretView).toList()));

        // 事件权限不足时保留其他区块，并单独提示事件读取失败。
        block(warnings, "事件", () -> out.setEvents(eventsOf(client, req.getNamespace(), req.getName())));
        return out;
    }

    /** 单块读取失败只影响该块：把原因记进 warnings，其余字段照常返回。 */
    private static void block(List<String> warnings, String label, Runnable read) {
        try {
            read.run();
        } catch (RuntimeException e) {
            // 单个区块不可读时给出提示，保留其他区块及已成功读取的空列表。
            log.warn("中间件实例详情读取失败，资源类型={}", label, FailureDiagnostics.diagnostic(e));
            warnings.add(label + "读取失败，" + readFailure(e));
        }
    }

    private static String readFailure(RuntimeException failure) {
        if (!(failure instanceof KubernetesClientException rejection)) {
            return "请稍后重试";
        }
        return rejection.getCode() == 403 ? "请检查访问权限（HTTP 403）" : KubernetesRejection.from(rejection).message();
    }

    /**
     * 集群对象是否属于这个中间件实例。三条判据（任一成立即可）：
     * <ul>
     *   <li>名字是实例名或以 {@code 实例名-} 开头（Operator 的 {@code <name>-pxc}/{@code -es-default}/{@code -1}）；</li>
     *   <li>ownerReferences 里有以实例名命名的属主（ECK 的 Kibana Deployment 是 {@code <name>-kb}，但属主是 Kibana CR）；</li>
     *   <li>带 Helm 的 {@code app.kubernetes.io/instance} 或平台的 {@code platform.coding/middleware-instance} 标签。</li>
     * </ul>
     * 只按前缀匹配会把 {@code mw-redis-abc12345x} 也算进来，所以要求跟着 {@code -}。
     */
    static boolean belongsToInstance(ObjectMeta meta, String name, String instanceId) {
        if (meta == null || name == null) {
            return false;
        }
        String objectName = meta.getName();
        if (objectName != null && (objectName.equals(name) || objectName.startsWith(name + "-"))) {
            return true;
        }
        Map<String, String> labels = meta.getLabels();
        if (labels != null) {
            if (name.equals(labels.get("app.kubernetes.io/instance"))) {
                return true;
            }
            if (instanceId != null && instanceId.equals(labels.get("platform.coding/middleware-instance"))) {
                return true;
            }
        }
        if (meta.getOwnerReferences() != null) {
            return meta.getOwnerReferences().stream()
                    .anyMatch(ref -> name.equals(ref.getName()));
        }
        return false;
    }

    /** CR 的 status.conditions（Operator 的就绪/初始化/失败信号都在这里）。 */
    static List<MiddlewareInstanceLiveDTO.ConditionView> conditionsOf(GenericKubernetesResource res) {
        List<MiddlewareInstanceLiveDTO.ConditionView> out = new ArrayList<>();
        if (res == null) {
            return out;
        }
        Object status = res.getAdditionalProperties().get("status");
        if (!(status instanceof Map<?, ?> st) || !(st.get("conditions") instanceof List<?> conditions)) {
            return out;
        }
        for (Object c : conditions) {
            if (!(c instanceof Map<?, ?> cm)) {
                continue;
            }
            MiddlewareInstanceLiveDTO.ConditionView v = new MiddlewareInstanceLiveDTO.ConditionView();
            v.setType(text(cm.get("type")));
            v.setStatus(text(cm.get("status")));
            v.setReason(text(cm.get("reason")));
            v.setMessage(text(cm.get("message")));
            v.setLastTransitionTime(text(cm.get("lastTransitionTime")));
            out.add(v);
        }
        return out;
    }

    /** 与该实例相关的最近事件（CR 本体、它建出来的 Pod/工作负载/Service 上的都算），最多 50 条。 */
    private static List<MiddlewareInstanceLiveDTO.EventView> eventsOf(
            KubernetesClient client, String namespace, String name) {
        return client.v1().events().inNamespace(namespace).list().getItems().stream()
                .filter(e -> e.getInvolvedObject() != null && e.getInvolvedObject().getName() != null)
                .filter(e -> {
                    String n = e.getInvolvedObject().getName();
                    return n.equals(name) || n.startsWith(name + "-");
                })
                .sorted((a, b) -> stampOf(b).compareTo(stampOf(a)))
                .limit(50)
                .map(e -> {
                    MiddlewareInstanceLiveDTO.EventView v = new MiddlewareInstanceLiveDTO.EventView();
                    v.setType(e.getType());
                    v.setReason(e.getReason());
                    v.setMessage(e.getMessage());
                    v.setObject(e.getInvolvedObject().getKind() + "/" + e.getInvolvedObject().getName());
                    v.setCount(e.getCount());
                    v.setLastTimestamp(stampOf(e));
                    return v;
                })
                .toList();
    }

    /** 事件的排序/展示时间：core v1 的 lastTimestamp 可能为空，退到 metadata.creationTimestamp。 */
    private static String stampOf(Event e) {
        if (e.getLastTimestamp() != null) {
            return e.getLastTimestamp();
        }
        if (e.getMetadata() != null && e.getMetadata().getCreationTimestamp() != null) {
            return e.getMetadata().getCreationTimestamp();
        }
        return "";
    }

    private static MiddlewareInstanceLiveDTO.WorkloadView workloadView(
            String kind, ObjectMeta meta,
            Integer desired, Integer ready, PodSpec podSpec) {
        MiddlewareInstanceLiveDTO.WorkloadView v = new MiddlewareInstanceLiveDTO.WorkloadView();
        v.setKind(kind);
        v.setName(meta == null ? null : meta.getName());
        v.setApiVersion("apps/v1");
        v.setDesiredReplicas(desired);
        v.setReadyReplicas(ready);
        v.setCreatedAt(meta == null ? null : meta.getCreationTimestamp());
        if (podSpec != null && podSpec.getContainers() != null) {
            v.setImages(podSpec.getContainers().stream()
                    .map(c -> c.getName() + ": " + c.getImage())
                    .collect(Collectors.joining(", ")));
        }
        return v;
    }

    private static MiddlewareInstanceLiveDTO.SecretView toSecretView(Secret secret) {
        MiddlewareInstanceLiveDTO.SecretView v = new MiddlewareInstanceLiveDTO.SecretView();
        if (secret.getMetadata() != null) {
            v.setName(secret.getMetadata().getName());
            v.setCreatedAt(secret.getMetadata().getCreationTimestamp());
        }
        v.setType(secret.getType());
        // 只给键名，不回传值：凭据本身要走连接方式卡片里的 Secret 引用
        v.setKeys(secret.getData() == null ? null : String.join(", ", secret.getData().keySet()));
        return v;
    }

    static MiddlewareInstanceLiveDTO.CrView toCrView(GenericKubernetesResource res) {
        MiddlewareInstanceLiveDTO.CrView v = new MiddlewareInstanceLiveDTO.CrView();
        v.setKind(res.getKind());
        v.setApiVersion(res.getApiVersion());
        if (res.getMetadata() != null) {
            v.setName(res.getMetadata().getName());
            v.setCreatedAt(res.getMetadata().getCreationTimestamp());
        }
        v.setYaml(Serialization.asYaml(res));
        return v;
    }

    private static String text(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    private static MiddlewareInstanceLiveDTO.PodView toPodView(Pod pod) {
        MiddlewareInstanceLiveDTO.PodView v = new MiddlewareInstanceLiveDTO.PodView();
        v.setName(pod.getMetadata() == null ? "" : pod.getMetadata().getName());
        v.setCreatedAt(pod.getMetadata() == null ? null : pod.getMetadata().getCreationTimestamp());
        v.setNode(pod.getSpec() == null ? null : pod.getSpec().getNodeName());
        if (pod.getStatus() != null) {
            v.setPhase(pod.getStatus().getPhase());
            int total = pod.getStatus().getContainerStatuses() == null ? 0
                    : pod.getStatus().getContainerStatuses().size();
            int ready = pod.getStatus().getContainerStatuses() == null ? 0
                    : (int) pod.getStatus().getContainerStatuses().stream()
                    .filter(c -> c.getReady() != null && c.getReady()).count();
            int restarts = pod.getStatus().getContainerStatuses() == null ? 0
                    : pod.getStatus().getContainerStatuses().stream()
                            .mapToInt(c -> c.getRestartCount() == null ? 0 : c.getRestartCount()).sum();
            v.setReady(total > 0 && ready == total);
            v.setReadyText(ready + "/" + total);
            v.setRestarts(restarts);
        }
        return v;
    }

    private static MiddlewareInstanceLiveDTO.PvcView toPvcView(PersistentVolumeClaim pvc) {
        MiddlewareInstanceLiveDTO.PvcView v = new MiddlewareInstanceLiveDTO.PvcView();
        v.setName(pvc.getMetadata() == null ? "" : pvc.getMetadata().getName());
        v.setCreatedAt(pvc.getMetadata() == null ? null : pvc.getMetadata().getCreationTimestamp());
        if (pvc.getStatus() != null) {
            v.setPhase(pvc.getStatus().getPhase());
            Quantity cap = pvc.getStatus().getCapacity() == null ? null
                    : pvc.getStatus().getCapacity().get("storage");
            v.setCapacity(cap == null ? null : cap.toString());
        }
        v.setStorageClass(pvc.getSpec() == null ? null : pvc.getSpec().getStorageClassName());
        return v;
    }

    private static MiddlewareInstanceLiveDTO.ServiceView toServiceView(Service svc) {
        MiddlewareInstanceLiveDTO.ServiceView v = new MiddlewareInstanceLiveDTO.ServiceView();
        v.setName(svc.getMetadata().getName());
        if (svc.getSpec() != null) {
            v.setType(svc.getSpec().getType());
            v.setClusterIp(svc.getSpec().getClusterIP());
            v.setPorts(svc.getSpec().getPorts() == null ? "" : svc.getSpec().getPorts().stream()
                    .map(p -> p.getPort() + "/" + p.getProtocol()).toList().stream()
                    .collect(Collectors.joining(",")));
        }
        return v;
    }
}
