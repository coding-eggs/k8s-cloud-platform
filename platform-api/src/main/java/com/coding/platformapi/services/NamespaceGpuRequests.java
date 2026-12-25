package com.coding.platformapi.services;

import com.coding.common.models.k8s.gpu.GpuCapacity;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.k8s.dto.GpuRequestOptions.Option;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.NamespaceRequest.GpuItem;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import java.math.BigDecimal;
import java.util.*;

/** 为命名空间申请整理 GPU 选项、配额快照和审核确认结果。 */
@Service
@RequiredArgsConstructor
public class NamespaceGpuRequests {
    private final K8sComponentClient client;

    GpuRequestOptions options(String cluster,String namespace) {
        return client.gpuOptions(new GpuNamespaceQuota.Query(cluster,namespace));
    }

    /** 记录申请时所选设备的规格和空间身份。 */
    static List<GpuItem> snapshot(List<GpuItem> input,GpuRequestOptions options) {
        Map<String, Option> catalog = index(options);
        ArrayList<GpuItem> result = new ArrayList<GpuItem>();
        HashSet<String> ids = new HashSet<String>();
        for (GpuItem item : input) {
            if (item == null || item.specId() == null || !ids.add(item.specId())) {
                throw new IllegalArgumentException("GPU 规格无效或重复");
            }
            Option spec = catalog.get(item.specId());
            if (spec == null || !"DRA".equals(spec.mode())) {
                throw new IllegalArgumentException("规格没有可执行的分项额度：" + item.specId());
            }
            long target = cards(item.targetValue());
            if (!Objects.equals(spec.hard(),item.baseline())) {
                throw new IllegalArgumentException("GPU 原上限已变化，请刷新：" + item.specId());
            }
            if (target <= Objects.requireNonNullElse(spec.hard(),0L)) {
                throw new IllegalArgumentException("申请目标总张数必须高于当前上限：" + item.specId());
            }
            GpuCapacity.checkLimit(spec.specId(), target, spec.allocatable());
            result.add(new GpuItem(spec.specId(),BigDecimal.valueOf(target),spec.hard(),spec.product(),spec.nominalGb(),
                    spec.resourceKey(),spec.mode(),spec.used(),options.namespaceUid(),options.revision()));
        }
        return List.copyOf(result);
    }

    private static long cards(BigDecimal number) {
        // 仅接受能精确转换为整数的数量，转换失败时进入后续参数错误分支。
        try {
            if (number != null && number.signum() > 0) {
                return number.longValueExact();
            }
        } catch (ArithmeticException ignored) { }
        throw new IllegalArgumentException("GPU 张数必须为正整数");
    }

    private static Map<String,Option> index(GpuRequestOptions options) {
        HashMap<String, Option> result = new HashMap<String,Option>();
        for (Option row : options.rows()) {
            result.put(row.specId(),row);
        }
        return result;
    }

    /** 审批时重新核对申请基线和规格。保留提交时的用量，执行时使用本次核对的配额版本。 */
    static List<GpuItem> confirm(List<GpuItem> submitted,GpuRequestOptions current) {
        List<GpuItem> checked = snapshot(submitted,current);
        ArrayList<GpuItem> result = new ArrayList<GpuItem>();
        for (int i = 0; i < submitted.size(); i++) {
            GpuItem old = submitted.get(i);
            GpuItem fresh = checked.get(i);
            // 对照申请时记录的资源和当前观测值，规格或命名空间变化时要求重新确认。
            if (!Objects.equals(old.namespaceUid(),fresh.namespaceUid()) || !Objects.equals(old.resourceKey(),fresh.resourceKey())
                    || !Objects.equals(old.product(),fresh.product()) || !Objects.equals(old.nominalGb(),fresh.nominalGb())
                    || !Objects.equals(old.mode(),fresh.mode())) {
                throw new IllegalArgumentException("申请时的 GPU 规格或执行条件已变化，请重新申请：" + old.specId());
            }
            result.add(new GpuItem(old.specId(),old.targetValue(),old.baseline(),old.product(),old.nominalGb(),
                    old.resourceKey(),fresh.mode(),old.used(),old.namespaceUid(),fresh.revision()));
        }
        return result;
    }

    /** 设备申请尚需确认时报告的状态。 */
    static class AwaitingConfirmation extends IllegalStateException {
        AwaitingConfirmation(String reason) { super(reason); }
    }

    /** 将确认的 GPU 资源配置应用到命名空间配额。 */
    void apply(NamespaceRequest request,String allocationUid) {
        String cluster = request.getClusterId(), ns = request.getNamespace();
        GpuNamespaceQuota.Query query = new GpuNamespaceQuota.Query(cluster,ns);
        GpuRequestOptions current = options(cluster,ns);
        String uid = current.namespaceUid();
        if (uid == null || allocationUid != null && !uid.equals(allocationUid)) {
            throw new IllegalStateException("GPU 申请关联的命名空间 UID 已变化");
        }
        Map<String, Option> catalog = index(current);
        LinkedHashMap<String, BigDecimal> changes = new LinkedHashMap<String,BigDecimal>();
        for (GpuItem item : request.getGpuItems()) {
            Option spec = catalog.get(item.specId());
            // 配额落地前再次核对空间身份和设备规格，避免把原申请套用到变化后的资源。
            if (item.namespaceUid() != null && !uid.equals(item.namespaceUid()) || spec == null
                    || !Objects.equals(spec.product(),item.product()) || !Objects.equals(spec.nominalGb(),item.nominalGb())
                    || !Objects.equals(spec.resourceKey(),item.resourceKey())
                    || !Objects.equals(item.mode(),spec.mode())) {
                throw new IllegalStateException("GPU 规格、执行能力或空间身份已变化：" + item.specId());
            }
            long target = cards(item.targetValue());
            // 重试时已达到目标的规格无需再次写入，只有待变更项才要求版本和原上限未变。
            if (Objects.equals(spec.hard(), target)) {
                continue;
            }
            if (!Objects.equals(spec.hard(),item.baseline()) || current.revision() != item.revision()) {
                throw new IllegalStateException("GPU 配额版本或原上限已变化，请重新核对：" + item.specId());
            }
            GpuCapacity.checkLimit(spec.specId(), target, spec.allocatable());
            changes.put(item.specId(),item.targetValue());
        }
        // 没有待写入项也要回读，逐项确认同一命名空间中的配额已经生效。
        GpuNamespaceQuota.View effective = changes.isEmpty() ? client.gpuQuotas(query) : client.applyGpuQuotas(
                new GpuNamespaceQuota.Change(cluster,ns,uid,current.revision(),changes,List.of()));
        if (uid.equals(effective.namespaceUid()) && "PENDING".equals(effective.state())) {
            throw new AwaitingConfirmation(Objects.requireNonNullElse(effective.message(),"等待集群确认 GPU 配额"));
        }
        if (!uid.equals(effective.namespaceUid()) || !"EFFECTIVE".equals(effective.state())) {
            throw new IllegalStateException("GPU 配额尚未生效：" + Objects.requireNonNullElse(effective.message(),effective.state()));
        }
        for (GpuItem item : request.getGpuItems()) {
            if (effective.rows().stream().noneMatch(row -> item.specId().equals(row.specId())
                    && Objects.equals(row.resourceKey(),item.resourceKey()) && Objects.equals(row.hard(),cards(item.targetValue()))
                    && "DRA".equals(row.mode()))) {
                throw new IllegalStateException("GPU 配额回读与审批目标不符：" + item.specId());
            }
        }
    }
}
