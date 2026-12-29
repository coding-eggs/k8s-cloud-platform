package com.coding.k8sserver.app;

import com.coding.common.models.app.AppEventDTO;
import com.coding.common.models.app.AppEventsRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectReference;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;

/** 读取应用事件，转换为按时间展示的事件视图。 */
@Service
public class AppEventsService {
    static final String APP_LABEL = "platform.coding/app";
    private static final String SERVICE_LABEL = "platform.coding/app-node";
    private final KubernetesClientFactory clients;

    public AppEventsService(KubernetesClientFactory clients) { this.clients = clients; }

    /** 应用自己的 Kubernetes 事件（排障第一现场）。 */
    public List<AppEventDTO> events(AppEventsRequestDTO req) {
        // 使用应用执行上下文中的租户身份读取资源和事件，查询范围限于本次请求的命名空间。
        KubernetesClient client = clients.getTenantClient(req.getClusterId(), req.getContext().tenantId());
        String ns = req.getNamespace();
        Map<String, String> selector = Map.of(APP_LABEL, req.getAppId());
        Map<String,String> byUid = new HashMap<>();
        // 按应用标签收集这五类资源，以线上 UID 关联事件和服务标识，避免同名旧对象混入。
        index(byUid,client.apps().deployments().inNamespace(ns).withLabels(selector).list().getItems());
        index(byUid,client.apps().statefulSets().inNamespace(ns).withLabels(selector).list().getItems());
        index(byUid,client.apps().replicaSets().inNamespace(ns).withLabels(selector).list().getItems());
        index(byUid,client.pods().inNamespace(ns).withLabels(selector).list().getItems());
        index(byUid,client.services().inNamespace(ns).withLabels(selector).list().getItems());
        int limit = req.getLimit() == null ? 200 : Math.max(1, Math.min(500, req.getLimit()));
        // 事件查询覆盖整个命名空间，先过滤归属和告警类型，再按时间截取结果。
        return client.v1().events().inNamespace(ns).list().getItems().stream()
                .filter(e -> e.getInvolvedObject() != null && ns.equals(e.getInvolvedObject().getNamespace())
                        && byUid.containsKey(e.getInvolvedObject().getUid()))
                .filter(e -> !Boolean.TRUE.equals(req.getWarningsOnly()) || "Warning".equalsIgnoreCase(e.getType()))
                .sorted(latestFirst()).limit(limit)
                .map(e -> {
                    AppEventDTO view = viewOf(e);
                    view.setServiceKey(byUid.get(view.getObjectUid()));
                    return view;
                }).toList();
    }

    private static void index(Map<String,String> byUid, List<? extends HasMetadata> resources) {
        for (HasMetadata resource : resources) {
            ObjectMeta meta = resource.getMetadata();
            if (meta.getUid() != null) {
                byUid.put(meta.getUid(),meta.getLabels().get(SERVICE_LABEL));
            }
        }
    }

    static String stampOf(Event e) {
        if (e.getSeries() != null && e.getSeries().getLastObservedTime() != null) {
            return e.getSeries().getLastObservedTime().getTime();
        }
        if (e.getLastTimestamp() != null && !e.getLastTimestamp().isBlank()) {
            return e.getLastTimestamp();
        }
        if (e.getEventTime() != null) {
            return e.getEventTime().getTime();
        }
        return e.getMetadata() == null ? null : e.getMetadata().getCreationTimestamp();
    }

    /** 按最近事件优先的顺序比较事件。 */
    public static Comparator<Event> latestFirst() {
        return Comparator.comparing(e -> {
            String time = stampOf(e);
            return time == null || time.isBlank() ? Instant.MIN : Instant.parse(time);
        },Comparator.reverseOrder());
    }

    /** 将集群事件投影为应用事件视图。 */
    public static AppEventDTO viewOf(Event e) {
        ObjectReference ref = e.getInvolvedObject();
        AppEventDTO v = new AppEventDTO();
        v.setType(e.getType());
        v.setReason(e.getReason());
        v.setMessage(e.getMessage());
        v.setObjectKind(ref.getKind());
        v.setObjectName(ref.getName());
        v.setObjectUid(ref.getUid());
        String stage = "OBJECT";
        if ("FailedCreate".equals(e.getReason()) && !"Pod".equals(ref.getKind())) {
            stage = "CREATE";
        }
        else if ("Pod".equals(ref.getKind())) {
            stage = Set.of("Scheduled","FailedScheduling").contains(Objects.toString(e.getReason(),"")) ? "SCHEDULING" : "RUNTIME";
        }
        v.setStage(stage);
        v.setCount(e.getSeries() == null ? e.getCount() : e.getSeries().getCount());
        v.setLastTimestamp(stampOf(e));
        v.setFirstTimestamp(e.getFirstTimestamp());
        return v;
    }
}
