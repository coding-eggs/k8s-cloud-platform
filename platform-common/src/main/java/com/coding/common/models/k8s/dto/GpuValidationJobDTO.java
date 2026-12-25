package com.coding.common.models.k8s.dto;

import lombok.Data;
import java.util.Map;

/** Stable attempt identity and scheduling constraints persisted by the validation worker. */
@Data
public class GpuValidationJobDTO {
    private String clusterId;
    private String attemptKey;
    private String nodeName;
    private String resourceKey;
    private String expectedProduct;
    private Long expectedMemoryGb;
    private String runtimeClassName;
    private String cudaRepository;
    private Map<String, String> nodeSelector = Map.of();
    private String jobUid;
    private Boolean archived;

    /** 单次 GPU 验收任务的执行结果。 */
    @Data
    public static class Result {
        private String status;
        private String reason;
        private String namespace;
        private String jobName;
        private String jobUid;
        private String podName;
        private String nodeName;
        private String gpuUuid;
        private String product;
        private String imageDigest;
        private String driverVersion;
        private String cudaVersion;
        private String startedAt;
        private String finishedAt;
        private String computation;
        private String log;
    }
}
