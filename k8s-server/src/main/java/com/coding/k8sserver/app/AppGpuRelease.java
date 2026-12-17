package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8sserver.kube.ManifestApplier;
import com.coding.k8sserver.services.GpuQuotaManagement;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class AppGpuRelease {
    static final String TEMPLATE_HASH = "platform.coding/gpu-template";
    private static final KubernetesSerialization K8S = new KubernetesSerialization();
    private final GpuQuotaManagement quotas;
    private final KubernetesClientFactory clients;

    View quota(String cluster, String namespace) { return quotas.read(new Query(cluster, namespace)); }

    static Row approved(View view, String specId) {
        if (view == null || !"EFFECTIVE".equals(view.state()))
            throw new IllegalArgumentException("目标命名空间 GPU 额度尚未生效：" + specId);
        return view.rows().stream().filter(r -> specId.equals(r.specId()) && r.hard() != null && r.hard() > 0
                && r.remaining() != null && ("ADMISSION".equals(r.mode()) || "NATIVE_KEY".equals(r.mode()))
                && r.selectors() != null && !r.selectors().isEmpty()).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("GPU 规格未获批或缺少可信整卡节点标签：" + specId));
    }

    record Live(PodTemplateSpec template, int replicas, int updatedReplicas) {}
    private record Scope(String namespace, String specId) {}

    /** Recheck cached manifests, and account for stable/canary separately against one balance per spec. */
    void check(String cluster, String manifest, View renderedQuota) {
        var views = new HashMap<String,View>();
        var needs = new HashMap<Scope,Long>();
        var objects = ManifestApplier.parse(manifest);
        var hpaMinimum = new HashMap<String,Integer>();
        for (var obj : objects) {
            if (!"HorizontalPodAutoscaler".equals(obj.getKind())) continue;
            var spec = AppGpuPlacement.map(obj.getAdditionalProperties().get("spec"));
            var ref = AppGpuPlacement.map(spec.get("scaleTargetRef"));
            if (spec.get("minReplicas") instanceof Number min)
                hpaMinimum.put(obj.getMetadata().getNamespace() + "/" + ref.get("name"), min.intValue());
        }
        for (var obj : objects) {
            if (!"Deployment".equals(obj.getKind()) && !"StatefulSet".equals(obj.getKind())) continue;
            var spec = AppGpuPlacement.map(obj.getAdditionalProperties().get("spec"));
            if (spec.get("template") == null) continue;
            var template = K8S.convertValue(spec.get("template"), PodTemplateSpec.class);
            if (template.getMetadata() == null) continue;
            String specId = template.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
            if (specId == null) continue; // CPU releases never read quota or talk to GPU inventory.
            String ns = obj.getMetadata().getNamespace();
            String name = obj.getMetadata().getName();
            var view = views.computeIfAbsent(ns, n -> renderedQuota == null ? quota(cluster,n) : renderedQuota);
            var row = approved(view, specId);
            validatePlacement(template, row);
            int cards = cards(template, row.resourceKey());
            var live = live(cluster, ns, name, obj.getKind());
            int replicas = spec.get("replicas") instanceof Number n ? n.intValue()
                    : Math.max(live.replicas(), hpaMinimum.getOrDefault(ns + "/" + name, 1));
            boolean sameTemplate = sameTemplate(cluster, obj, template, live.template());
            long extra = additional(row, cards, replicas, live, "Deployment".equals(obj.getKind()), sameTemplate);
            long sum = needs.merge(new Scope(ns, specId), extra, Math::addExact);
            if ((long)cards * replicas > row.hard() || sum > row.remaining())
                throw new IllegalArgumentException(name + " 主容器 GPU 规格 " + specId + " 配额不足：可用 "
                        + row.remaining() + " 张，本次发布需新增 " + sum + " 张");
        }
    }

    private Live live(String cluster, String ns, String name, String kind) {
        var apps = clients.getAdminClient(cluster).apps();
        if ("Deployment".equals(kind)) {
            var d = apps.deployments().inNamespace(ns).withName(name).get();
            if (d == null) return new Live(null, 0, 0);
            var status = d.getStatus();
            return new Live(d.getSpec().getTemplate(), number(d.getSpec().getReplicas()), status != null
                    && Objects.equals(status.getObservedGeneration(),d.getMetadata().getGeneration())
                    ? number(status.getUpdatedReplicas()) : 0);
        }
        var s = apps.statefulSets().inNamespace(ns).withName(name).get();
        if (s == null) return new Live(null, 0, 0);
        var status = s.getStatus();
        return new Live(s.getSpec().getTemplate(), number(s.getSpec().getReplicas()), status != null
                && Objects.equals(status.getObservedGeneration(),s.getMetadata().getGeneration())
                ? number(status.getUpdatedReplicas()) : 0);
    }

    private static int number(Integer value) { return value == null ? 0 : value; }

    private boolean sameTemplate(String cluster, GenericKubernetesResource obj, PodTemplateSpec target, PodTemplateSpec live) {
        if (live == null || live.getMetadata() == null) return false;
        String hash = target.getMetadata().getAnnotations().get(TEMPLATE_HASH);
        if (hash == null || !hash.matches("[a-f0-9]{64}") || !hash.equals(live.getMetadata().getAnnotations().get(TEMPLATE_HASH)))
            return false;
        if (target.equals(live)) return true;
        // Admission and API defaults can make the persisted template differ from its Helm input.
        // Use the same SSA manager as apply to distinguish a replay from an actual template change.
        var effective = clients.getAdminClient(cluster).resource(obj).dryRun()
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        var projected = AppGpuPlacement.map(effective.getAdditionalProperties().get("spec")).get("template");
        return projected != null && live.equals(K8S.convertValue(projected, PodTemplateSpec.class));
    }

    private static long additional(Row row, int cards, int replicas, Live live, boolean deployment, boolean sameTemplate) {
        // The controller already accepted these replicas, even if its old ReplicaSet still owns all
        // the Pods or status.observedGeneration has not caught up. Only a scale-up adds demand.
        if (sameTemplate) return (long)cards * Math.max(0, replicas - live.replicas());
        long desired = (long)cards * replicas;
        var prior = live.template();
        if (replicas == 0 || prior == null || prior.getMetadata() == null
                || !row.specId().equals(prior.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL))) return desired;
        // Only replicas observed for the controller's current template can already consume this spec.
        if (prior.getSpec().getContainers().stream().filter(c -> "app".equals(c.getName()))
                .noneMatch(c -> c.getResources() != null && c.getResources().getLimits().containsKey(row.resourceKey())))
            return desired; // A newly approved device key has a separate capacity balance.
        int priorCards = cards(prior, row.resourceKey());
        long retained = (long)priorCards * live.updatedReplicas();
        long growth = Math.max(0, desired - retained);
        // A small default Deployment rollout has maxUnavailable=0 and needs room for its first new Pod.
        if (deployment && replicas < 4 && retained > 0) return Math.max(cards, growth);
        return growth;
    }

    static int cards(PodTemplateSpec template, String key) {
        var main = template.getSpec().getContainers().stream().filter(c -> "app".equals(c.getName())).findFirst();
        var res = main.map(c -> c.getResources()).orElse(null);
        var limit = res == null ? null : res.getLimits().get(key);
        var request = res == null ? null : res.getRequests().get(key);
        if (limit != null) {
            int count = limit.getNumericalAmount().intValueExact();
            if (count > 0 && (request == null || request.getNumericalAmount().compareTo(limit.getNumericalAmount()) == 0))
                return count;
        }
        throw new IllegalArgumentException("主容器 GPU 请求与当前规格资源键不符：" + key);
    }

    private static void validatePlacement(PodTemplateSpec template, Row row) {
        var spec = template.getSpec();
        var affinity = spec.getAffinity() == null ? null : spec.getAffinity().getNodeAffinity();
        var required = affinity == null ? null : affinity.getRequiredDuringSchedulingIgnoredDuringExecution();
        if (required != null && !required.getNodeSelectorTerms().isEmpty()) {
            for (var term : required.getNodeSelectorTerms()) {
                var fixed = new HashMap<>(spec.getNodeSelector());
                for (var exp : term.getMatchExpressions()) {
                    if ("In".equals(exp.getOperator()) && exp.getValues().size() == 1)
                        fixed.put(exp.getKey(), exp.getValues().getFirst());
                }
                if (row.selectors().stream().noneMatch(s -> !s.isEmpty() && fixed.entrySet().containsAll(s.entrySet())))
                    throw changed(row);
            }
        } else if (row.selectors().stream().noneMatch(s -> !s.isEmpty() && spec.getNodeSelector().entrySet().containsAll(s.entrySet())))
            throw changed(row);
    }

    private static IllegalArgumentException changed(Row row) {
        return new IllegalArgumentException("当前整卡规格标签与已渲染的 GPU 节点约束冲突，请重新发布：" + row.specId());
    }
}
