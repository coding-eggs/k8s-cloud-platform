package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import com.coding.k8sserver.kube.ManifestApplier;
import com.coding.k8sserver.services.GpuQuotaManagement;
import com.coding.k8sserver.services.GpuRollout;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceRequirements;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

/** 在应用发布时核对 GPU 申请、已批准配额和滚动更新条件。 */
@Service
@RequiredArgsConstructor
public class AppGpuRelease {
    private static final KubernetesSerialization K8S = new KubernetesSerialization();
    private final GpuQuotaManagement quotas;
    private final KubernetesClientFactory clients;

    View quota(String cluster, String namespace) { return quotas.read(new Query(cluster, namespace)); }

    static Row approved(View view, String specId) {
        if (view == null || !"EFFECTIVE".equals(view.state())) {
            throw new BusinessValidationException("目标命名空间 GPU 额度尚未生效：" + specId);
        }
        return view.rows().stream().filter(r -> specId.equals(r.specId()) && r.hard() != null && r.hard() > 0
                && r.remaining() != null && "DRA".equals(r.mode()) && (GpuNamespaceQuota.RESOURCE_PREFIX + specId).equals(r.resourceKey())).findFirst()
                .orElseThrow(() -> new BusinessValidationException("GPU 规格未获批或DRA 设备不可用：" + specId));
    }

    /**
     * 按命名空间与规格限定的 GPU 检查范围。
     *
     * @param namespace 命名空间名称
     * @param specId GPU 规格标识
     */
    private record Scope(String namespace, String specId) {}

    /** Validate declared steady-state demand. Kubernetes accounts for live Pods, including rolling updates. */
    void check(String cluster, String tenant, String manifest, View renderedQuota) {
        HashMap<String, GpuNamespaceQuota.View> views = new HashMap<String,View>();
        HashMap<Scope, Long> needs = new HashMap<Scope,Long>();
        List<GenericKubernetesResource> objects = ManifestApplier.parse(manifest);
        HashMap<String, Integer> hpaMinimum = new HashMap<String,Integer>();
        for (GenericKubernetesResource obj : objects) {
            if (!"HorizontalPodAutoscaler".equals(obj.getKind())) {
                continue;
            }
            Map<String, Object> spec = AppGpuPlacement.map(obj.getAdditionalProperties().get("spec"));
            Map<String, Object> ref = AppGpuPlacement.map(spec.get("scaleTargetRef"));
            if (spec.get("minReplicas") instanceof Number min) {
                hpaMinimum.put(obj.getMetadata().getNamespace() + "/" + ref.get("name"), min.intValue());
            }
        }
        for (GenericKubernetesResource obj : objects) {
            if (!"Deployment".equals(obj.getKind()) && !"StatefulSet".equals(obj.getKind())) {
                continue;
            }
            Map<String, Object> spec = AppGpuPlacement.map(obj.getAdditionalProperties().get("spec"));
            if (spec.get("template") == null) {
                continue;
            }
            PodTemplateSpec template = K8S.convertValue(spec.get("template"), PodTemplateSpec.class);
            if (template.getMetadata() == null) {
                continue;
            }
            String specId = template.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL);
            if (specId == null) {
                continue; // CPU releases never read quota or talk to GPU inventory.
            }
            String ns = obj.getMetadata().getNamespace();
            String name = obj.getMetadata().getName();
            GpuNamespaceQuota.View view =
                    views.computeIfAbsent(ns, n -> renderedQuota == null ? quota(cluster,n) : renderedQuota);
            GpuNamespaceQuota.Row row = approved(view, specId);
            int cards = cards(template, row.resourceKey());
            int replicas = spec.get("replicas") instanceof Number n ? n.intValue()
                    : hpaMinimum.getOrDefault(ns + "/" + name, 1);
            if ("Deployment".equals(obj.getKind()) && !spec.containsKey("strategy")) {
                checkDefaultRollout(cluster, tenant, ns, name, template, row, cards, replicas);
            }
            long sum = needs.merge(new Scope(ns, specId), (long) cards * replicas, Math::addExact);
            if (sum > row.hard()) {
                throw new BusinessValidationException(name + " 的 GPU 规格 " + specId + " 获批上限为 "
                        + row.hard() + " 张，本次发布声明 " + sum + " 张");
            }
        }
    }

    // The default Deployment strategy rounds 25% unavailable down to zero for 1–3 replicas.
    // Only reject a confirmed replacement. Creation, scale-only changes and retries of the same
    // template must remain possible even when the previous replica uses the full allowance.
    private void checkDefaultRollout(String cluster, String tenant, String ns, String name, PodTemplateSpec next,
                                     Row row, int cards, int replicas) {
        if (!GpuRollout.needsExtraPod(null, replicas) || row.used() == null || row.used() == 0) {
            return;
        }
        boolean quotaShort = row.remaining() < cards;
        boolean supplyShort = row.allocatable() != null && row.allocatable() < row.used() + cards;
        if (!quotaShort && !supplyShort) {
            return;
        }
        // 额外副本可能超出余量时才以租户身份读取现有部署，区分模板替换与新建或扩缩容。
        Deployment live =
                clients.getTenantClient(cluster, tenant).apps().deployments().inNamespace(ns).withName(name).get();
        // 仅在已有副本数和可用副本数都与目标一致时继续执行后续检查。
        if (live == null || live.getSpec() == null || live.getStatus() == null
                || !Objects.equals(live.getSpec().getReplicas(), replicas)
                || !Objects.equals(live.getStatus().getAvailableReplicas(), replicas)) {
            return;
        }
        PodTemplateSpec prior = live.getSpec().getTemplate();
        if (prior == null || prior.getMetadata() == null
                || !row.specId().equals(prior.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL))) {
            return;
        }
        Container oldApp = appContainer(prior);
        Container newApp = appContainer(next);
        if (oldApp == null || newApp == null) {
            return;
        }
        Quantity oldLimit =
                oldApp.getResources() == null ? null : oldApp.getResources().getLimits().get(row.resourceKey());
        if (oldLimit == null) {
            return;
        }
        int oldCards = oldLimit.getNumericalAmount().intValueExact();
        boolean changed = oldCards != cards || !Objects.equals(oldApp.getImage(), newApp.getImage())
                || !Objects.equals(oldApp.getCommand(), newApp.getCommand())
                || !Objects.equals(oldApp.getArgs(), newApp.getArgs())
                || !Objects.equals(prior.getMetadata().getAnnotations().get("platform.coding/config-hash"),
                                   next.getMetadata().getAnnotations().get("platform.coding/config-hash"));
        if (!changed) {
            return;
        }
        // A larger replacement can fit after each release, so compare supply to the actual old footprint.
        GpuRollout.checkOverlap(name, row, oldCards, cards, replicas);
    }

    private static Container appContainer(PodTemplateSpec template) {
        return template.getSpec().getContainers().stream().filter(c -> "app".equals(c.getName())).findFirst().orElse(null);
    }

    static int cards(PodTemplateSpec template, String key) {
        Container main = appContainer(template);
        ResourceRequirements res = main == null ? null : main.getResources();
        Quantity limit = res == null ? null : res.getLimits().get(key);
        Quantity request = res == null ? null : res.getRequests().get(key);
        if (limit != null) {
            int count = limit.getNumericalAmount().intValueExact();
            if (count > 0 && (request == null || request.getNumericalAmount().compareTo(limit.getNumericalAmount()) == 0)) {
                return count;
            }
        }
        throw new BusinessValidationException("主容器 GPU 请求与当前规格资源键不符：" + key);
    }

}
