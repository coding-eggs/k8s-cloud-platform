package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8sserver.kube.ManifestApplier;
import com.coding.k8sserver.services.GpuQuotaManagement;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class AppGpuRelease {
    private static final KubernetesSerialization K8S = new KubernetesSerialization();
    private final GpuQuotaManagement quotas;

    View quota(String cluster, String namespace) { return quotas.read(new Query(cluster, namespace)); }

    static Row approved(View view, String specId) {
        if (view == null || !"EFFECTIVE".equals(view.state()))
            throw new IllegalArgumentException("目标命名空间 GPU 额度尚未生效：" + specId);
        return view.rows().stream().filter(r -> specId.equals(r.specId()) && r.hard() != null && r.hard() > 0
                && r.remaining() != null && "DRA".equals(r.mode()) && (com.coding.common.models.k8s.dto.GpuNamespaceQuota.RESOURCE_PREFIX + specId).equals(r.resourceKey())).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("GPU 规格未获批或DRA 设备不可用：" + specId));
    }

    private record Scope(String namespace, String specId) {}

    /** Validate declared steady-state demand. Kubernetes accounts for live Pods, including rolling updates. */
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
            int cards = cards(template, row.resourceKey());
            int replicas = spec.get("replicas") instanceof Number n ? n.intValue()
                    : hpaMinimum.getOrDefault(ns + "/" + name, 1);
            long sum = needs.merge(new Scope(ns, specId), (long) cards * replicas, Math::addExact);
            if (sum > row.hard())
                throw new IllegalArgumentException(name + " 的 GPU 规格 " + specId + " 获批上限为 "
                        + row.hard() + " 张，本次发布声明 " + sum + " 张");
        }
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

}
