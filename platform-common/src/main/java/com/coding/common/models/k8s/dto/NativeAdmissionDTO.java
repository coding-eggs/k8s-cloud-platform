package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/**
 * 汇总集群对原生准入策略的支持情况、策略及绑定关系。
 *
 * @param supported 集群是否支持原生准入策略
 * @param policies 策略列表
 * @param bindings 策略绑定列表
 */
public record NativeAdmissionDTO(boolean supported, List<Entry> policies, List<Entry> bindings) {
    /** 原生准入资源种类。 */
    public enum Kind { ValidatingAdmissionPolicy, ValidatingAdmissionPolicyBinding }
    /** 准入配置的变更类型。 */
    public enum Action { CREATE, UPDATE, DELETE }

    /**
     * 单条准入配置的展示信息。
     *
     * @param kind 准入资源类型
     * @param name 资源名称
     * @param uid 资源 UID
     * @param resourceVersion 资源版本号
     * @param managedBy 资源管理方
     * @param spec 资源规格
     * @param warnings 配置警告
     * @param pending 是否处于待处理状态
     */
    public record Entry(Kind kind, String name, String uid, String resourceVersion, String managedBy,
                        Map<String, Object> spec, List<String> warnings, boolean pending) {}

    /**
     * 准入策略操作请求。
     *
     * @param clusterId 集群标识
     * @param kind 准入资源类型
     * @param action 请求操作
     * @param name 资源名称
     * @param uid 资源 UID
     * @param resourceVersion 资源版本号
     * @param spec 资源规格
     * @param confirmation 操作确认信息
     * @param previewId 预览标识
     */
    public record Request(String clusterId, Kind kind, Action action, String name, String uid, String resourceVersion,
                          Map<String, Object> spec, String confirmation, String previewId) {}

    /**
     * 准入变更预览。
     *
     * @param yaml 预览的 YAML 内容
     * @param bindings 关联绑定
     * @param deny 是否有绑定的校验动作包含 {@code Deny}
     * @param previewId 预览标识
     */
    public record Preview(String yaml, List<String> bindings, boolean deny, String previewId) {}
}
