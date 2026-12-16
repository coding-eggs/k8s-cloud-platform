package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

public final class GpuNamespaceQuota {
    private GpuNamespaceQuota() {}
    public record Query(String clusterId, String namespace) {}
    public record Change(String clusterId, String namespace, String namespaceUid, Long revision,
                         Map<String,java.math.BigDecimal> limits, List<String> revoke) {}
    public record Row(String specId, String resourceKey, String mode, Long hard, Long used, Long remaining,
                      List<Map<String,String>> selectors) {}
    public record View(String namespaceUid, long revision, String state, String message, boolean admissionReady,
                       List<Row> rows, Map<String,Long> totalLimits, boolean admissionInstalled,
                       String admissionGateway, String admissionPolicy) {
        public View(String namespaceUid, long revision, String state, String message, boolean admissionReady,
                    List<Row> rows, Map<String,Long> totalLimits) {
            this(namespaceUid, revision, state, message, admissionReady, rows, totalLimits, admissionReady, null, null);
        }
    }
}
