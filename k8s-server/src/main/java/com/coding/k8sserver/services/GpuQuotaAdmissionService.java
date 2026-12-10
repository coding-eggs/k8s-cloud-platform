package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import io.fabric8.kubernetes.api.model.Binding;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.admission.v1.*;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.util.*;

@Service
@RequiredArgsConstructor
public class GpuQuotaAdmissionService {
    private final KubernetesClientFactory clients;
    private final GpuQuotaLedger ledger;
    private static final KubernetesSerialization JSON = new KubernetesSerialization();

    public AdmissionResponse admit(String cluster, AdmissionRequest request) {
        var response = new AdmissionResponseBuilder().withUid(request.getUid());
        try {
            validate(cluster, request);
            return response.withAllowed(true).build();
        } catch (IllegalArgumentException denied) {
            return response.withAllowed(false).withStatus(new StatusBuilder().withCode(403)
                    .withMessage(denied.getMessage()).build()).build();
        }
    }

    private void validate(String cluster, AdmissionRequest req) {
        String ns = req.getNamespace();
        if (ns == null || ns.isBlank() || req.getKind() == null) throw denied("缺少命名空间或资源类型");
        var client = clients.getAdminClient(cluster);
        var rules = GpuQuotaRules.observe(client);
        if ("Binding".equals(req.getKind().getKind()) && "CREATE".equals(req.getOperation())) {
            var binding = JSON.convertValue(req.getObject(), Binding.class);
            if (binding.getMetadata() == null || binding.getMetadata().getName() == null
                    || binding.getTarget() == null || !"Node".equals(binding.getTarget().getKind()))
                throw denied("无效的 Pod 节点绑定");
            var pod = client.pods().inNamespace(ns).withName(binding.getMetadata().getName()).get();
            if (pod == null) throw denied("待绑定的 Pod 不存在");
            rules.checkBinding(pod, binding.getTarget().getName(), req.getUserInfo().getUsername());
            return;
        }
        if (!"Pod".equals(req.getKind().getKind())) throw denied("不支持的 GPU 准入对象");
        Pod pod = JSON.convertValue(req.getObject(), Pod.class);
        if (pod.getMetadata() == null || !ns.equals(pod.getMetadata().getNamespace())) throw denied("命名空间与 Pod 不符");
        if ("UPDATE".equals(req.getOperation())) {
            Pod old = JSON.convertValue(req.getOldObject(), Pod.class);
            if (old == null || !Objects.equals(old.getMetadata().getUid(),pod.getMetadata().getUid()))
                throw denied("Pod 更新身份不符");
            if (Objects.equals(old.getSpec(),pod.getSpec()) && Objects.equals(
                    old.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL),
                    pod.getMetadata().getLabels().get(GpuQuotaRules.SPEC_LABEL))) return;
            if (!rules.classifyExisting(old).equals(rules.classifyExisting(pod))
                    || !Objects.equals(old.getSpec().getNodeName(),pod.getSpec().getNodeName()))
                throw denied("运行中的 Pod 不可变更 GPU 规格、数量或绑定节点");
            return;
        }
        if (!"CREATE".equals(req.getOperation())) throw denied("不支持的 GPU 准入操作");
        var amounts = rules.classify(pod);
        if (amounts.isEmpty()) return;
        var namespace = client.namespaces().withName(ns).get();
        if (namespace == null || namespace.getMetadata().getDeletionTimestamp() != null) throw denied("命名空间不存在或正在删除");
        ledger.reserve(cluster, ns, namespace.getMetadata().getUid(), req.getUid(), pod.getMetadata().getName(),
                pod.getMetadata().getUid(), Boolean.TRUE.equals(req.getDryRun()), approved -> {
                    for (var id : amounts.keySet()) {
                        if (approved.stream().noneMatch(row -> id.equals(row.specId())
                                && Objects.equals(row.resourceKey(),rules.resourceKeys().get(id))
                                && Set.copyOf(row.selectors()).equals(Set.copyOf(rules.selectors(id)))))
                            throw denied("规格未获批或节点映射已变化：" + id);
                    }
                    return amounts;
                });
    }

    private static IllegalArgumentException denied(String reason) { return new IllegalArgumentException(reason); }
}
