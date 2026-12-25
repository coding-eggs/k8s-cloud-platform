package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/** 汇总集群对原生准入策略的支持情况、策略及绑定关系。 */
public record NativeAdmissionDTO(boolean supported, List<Entry> policies, List<Entry> bindings) {
    /** 原生准入资源种类。 */
    public enum Kind { ValidatingAdmissionPolicy, ValidatingAdmissionPolicyBinding }
    /** 准入配置的变更类型。 */
    public enum Action { CREATE, UPDATE, DELETE }

    /** 单条准入配置的展示信息。 */
    public record Entry(Kind kind, String name, String uid, String resourceVersion, String managedBy,
                        Map<String, Object> spec, List<String> warnings, boolean pending) {}

    /** 准入策略操作请求。 */
    public record Request(String clusterId, Kind kind, Action action, String name, String uid, String resourceVersion,
                          Map<String, Object> spec, String confirmation, String previewId) {}

    /** 准入变更预览。 */
    public record Preview(String yaml, List<String> bindings, boolean deny, String previewId) {}
}
