package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppEventDTO;
import com.coding.common.models.k8s.dto.ObjectDiagnostics;
import com.coding.common.models.k8s.dto.ObjectDiagnostics.Query;
import com.coding.k8sserver.app.AppEventsService;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventList;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Supplier;

/** 读取指定集群对象的诊断信息。 */
@Service
public class ObjectDiagnosticsService {
    /**
     * 查询资源事件与诊断提示。
     *
     * @param client 访问目标集群的客户端
     * @param query 包含对象类型、命名空间、名称和预期 UID 的查询条件，UID 不匹配时不查询同名替代对象的事件
     */
    public ObjectDiagnostics read(KubernetesClient client, Query query) {
        String ns = query.namespace(), name = query.name();
        String kind = query.kind().toLowerCase(Locale.ROOT);
        HasMetadata root = switch (kind) {
            case "pod" -> client.pods().inNamespace(ns).withName(name).get();
            case "deployment" -> client.apps().deployments().inNamespace(ns).withName(name).get();
            case "statefulset" -> client.apps().statefulSets().inNamespace(ns).withName(name).get();
            case "daemonset" -> client.apps().daemonSets().inNamespace(ns).withName(name).get();
            case "job" -> client.batch().v1().jobs().inNamespace(ns).withName(name).get();
            case "cronjob" -> client.batch().v1().cronjobs().inNamespace(ns).withName(name).get();
            default -> throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "不支持的工作负载类型");
        };
        if (root == null || query.uid() == null || query.uid().isBlank() || !query.uid().equals(root.getMetadata().getUid())) {
            return new ObjectDiagnostics(List.of(), List.of("对象已被删除或重新创建，请重新加载详情。"));
        }

        List<String> notices = new ArrayList<>();
        Set<String> owners = new HashSet<>(Set.of(query.uid()));
        if ("deployment".equals(kind)) {
            // 先收集由当前 Deployment 控制的 ReplicaSet UID，再用它们匹配下层 Pod。
            addChildren(owners, readList(() -> client.apps().replicaSets().inNamespace(ns).list().getItems(), "ReplicaSet", notices));
        } else if ("cronjob".equals(kind)) {
            // 从 CronJob 的属主关系找到派生 Job，后续按 Job UID 关联执行 Pod。
            addChildren(owners, readList(() -> client.batch().v1().jobs().inNamespace(ns).list().getItems(), "Job", notices));
        }
        boolean pod = "pod".equals(kind);
        if (!pod) {
            // 只加入控制器 UID 已被确认的 Pod，避免同名或同标签的无关资源混入。
            addChildren(owners, readList(() -> client.pods().inNamespace(ns).list().getItems(), "Pod", notices));
        }
        NonNamespaceOperation<Event, EventList, Resource<Event>> scopedEvents = client.v1().events().inNamespace(ns);
        // 单个 Pod 直接按 UID 查询事件，控制器则读取空间内事件后按整组 UID 过滤。
        List<Event> events = readList(() -> (pod ? scopedEvents.withField("involvedObject.uid",query.uid()) : scopedEvents)
                .list().getItems(), "Kubernetes 事件", notices);
        List<AppEventDTO> result = events.stream().filter(e -> e.getInvolvedObject() != null
                        && ns.equals(e.getInvolvedObject().getNamespace()) && owners.contains(e.getInvolvedObject().getUid()))
                .sorted(AppEventsService.latestFirst())
                .limit(100).map(AppEventsService::viewOf).toList();
        return new ObjectDiagnostics(result, notices);
    }

    private static void addChildren(Set<String> owners, List<? extends HasMetadata> children) {
        Set<String> parents = Set.copyOf(owners);
        for (HasMetadata child : children) {
            ObjectMeta meta = child.getMetadata();
            if (meta == null || meta.getUid() == null || meta.getOwnerReferences() == null) {
                continue;
            }
            if (meta.getOwnerReferences().stream().anyMatch(o -> Boolean.TRUE.equals(o.getController())
                    && o.getUid() != null && parents.contains(o.getUid()))) {
                owners.add(meta.getUid());
            }
        }
    }

    private static <T> List<T> readList(Supplier<List<T>> read, String resource, List<String> notices) {
        try {
            return read.get();
        } catch (KubernetesClientException e) {
            if (e.getCode() != 403) {
                throw e;
            }
            // 仅列举权限不足时以空列表继续收集其他事件，同时提示结果可能不完整。
            notices.add("缺少读取 " + resource + " 的权限，事件记录可能不完整。");
            return List.of();
        }
    }
}
