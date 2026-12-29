package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row;
import com.coding.k8score.operations.core.GpuQuotaRules;
import java.util.*;

/** 将 GPU 放置约束合入应用的调度配置。 */
final class AppGpuPlacement {
    private AppGpuPlacement() {}

    /** 在工作负载中写入规格标签，已有不同规格时拒绝覆盖；缺少 GPU 容忍项时才补入。 */
    static void constrain(Map<String, Object> workload, Row row) {
        Map<String, Object> labels = map(workload.get("podLabels"));
        Object existing = labels.put(GpuQuotaRules.SPEC_LABEL, row.specId());
        if (existing != null && !existing.equals(row.specId())) {
            throw new BusinessValidationException("GPU 规格标记冲突");
        }
        workload.put("podLabels", labels);
        ArrayList<Object> tolerations = new ArrayList<Object>();
        if (workload.get("tolerations") instanceof List<?> items) {
            tolerations.addAll(items);
        }
        if (tolerations.stream().noneMatch(t -> "nvidia.com/gpu".equals(map(t).get("key")))) {
            tolerations.add(Map.of("key","nvidia.com/gpu","operator","Exists","effect","NoSchedule"));
        }
        workload.put("tolerations",tolerations);
    }

    /** 浅拷贝映射以便修改顶层字段，非映射输入得到空表。调用方按字符串键使用，此处不逐项校验键类型。 */
    @SuppressWarnings("unchecked")
    static Map<String,Object> map(Object value) {
        return value instanceof Map<?,?> m ? new LinkedHashMap<>((Map<String,Object>) m) : new LinkedHashMap<>();
    }
}
