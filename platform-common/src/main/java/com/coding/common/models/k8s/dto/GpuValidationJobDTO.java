package com.coding.common.models.k8s.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.Map;
import lombok.Data;

/** GPU 验收尝试的稳定身份与调度约束。 */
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

    /** 仅本轮盘点确认原节点的目标规格已用满，不能写入快照后跨轮沿用。 */
    @JsonIgnore
    private boolean targetBusy;

    /** 补读日志时从原有证据恢复的 Pod UID，不改变创建 Job 时保存的请求。 */
    @JsonIgnore
    private String expectedPodUid;

    /** 单次 GPU 验收任务的执行结果。 */
    @Data
    public static class Result {
        private String status;
        private String reason;
        private String namespace;
        private String jobName;
        private String jobUid;
        private String podName;
        /** 归档恢复时校验原 Pod 身份，防止误收同名替换对象的日志。 */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private String podUid;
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
        /** 已取得判定结果，但终止容器的日志尚未归档，此时不允许删除 Job。 */
        @JsonInclude(JsonInclude.Include.NON_DEFAULT)
        private boolean logPending;
    }
}
