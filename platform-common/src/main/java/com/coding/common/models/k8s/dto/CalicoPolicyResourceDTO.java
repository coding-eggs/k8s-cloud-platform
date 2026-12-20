package com.coding.common.models.k8s.dto;

import lombok.Data;

import java.util.Map;

/** Calico 集群级主机端点和全局网络策略。保留完整 spec，身份和所有权由服务端判定。 */
@Data
public class CalicoPolicyResourceDTO {
    private String clusterId;
    private String labelSelector;
    private String apiVersion;
    private String kind;
    private String name;
    private Map<String, String> labels;
    private Map<String, String> annotations;
    private Map<String, Object> spec;
    private String resourceVersion;
    private String creationTime;
    private boolean managed;
    private String readOnlyReason;
}
