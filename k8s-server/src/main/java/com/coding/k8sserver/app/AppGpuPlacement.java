package com.coding.k8sserver.app;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row;
import com.coding.k8score.operations.core.GpuQuotaRules;
import java.util.*;

final class AppGpuPlacement {
    private AppGpuPlacement() {}

    static void constrain(Map<String, Object> workload, Row row) {
        Map<String, Object> labels = map(workload.get("podLabels"));
        Object existing = labels.put(GpuQuotaRules.SPEC_LABEL, row.specId());
        if (existing != null && !existing.equals(row.specId())) {
            throw new IllegalArgumentException("GPU 规格标记冲突");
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

    @SuppressWarnings("unchecked")
    static Map<String,Object> map(Object value) {
        return value instanceof Map<?,?> m ? new LinkedHashMap<>((Map<String,Object>) m) : new LinkedHashMap<>();
    }
}
