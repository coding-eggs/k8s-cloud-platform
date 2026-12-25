package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;

/**
 * 汇总集群对原生准入策略的支持情况、策略及绑定关系。
 *
 * @param supported 集群是否支持原生准入策略
 * @param policies 策略列表
 * @param bindings 策略绑定列表
 */
@Schema(description = "集群原生准入能力及策略与绑定清单")
public record NativeAdmissionDTO(
        @Schema(description = "集群是否支持原生准入策略") boolean supported,
        @Schema(description = "策略列表") List<Entry> policies,
        @Schema(description = "策略绑定列表") List<Entry> bindings) {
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
    @Schema(description = "原生准入策略或绑定的配置与警告信息")
    public record Entry(
            @Schema(description = "准入资源类型") Kind kind,
            @Schema(description = "资源名称") String name,
            @Schema(description = "资源 UID") String uid,
            @Schema(description = "资源版本号") String resourceVersion,
            @Schema(description = "资源管理方") String managedBy,
            @Schema(description = "资源规格") Map<String, Object> spec,
            @Schema(description = "配置警告") List<String> warnings,
            @Schema(description = "是否处于待处理状态") boolean pending) {}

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
    @Schema(name = "NativeAdmissionRequest", description = "原生准入策略或绑定的操作请求")
    public record Request(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "准入资源类型") Kind kind,
            @Schema(description = "请求操作") Action action,
            @Schema(description = "资源名称") String name,
            @Schema(description = "资源 UID") String uid,
            @Schema(description = "资源版本号") String resourceVersion,
            @Schema(description = "资源规格") Map<String, Object> spec,
            @Schema(description = "操作确认信息") String confirmation,
            @Schema(description = "预览标识") String previewId) {}

    /**
     * 准入变更预览。
     *
     * @param yaml 预览的 YAML 内容
     * @param bindings 关联绑定
     * @param deny 是否有绑定的校验动作包含 {@code Deny}
     * @param previewId 预览标识
     */
    @Schema(name = "NativeAdmissionPreview", description = "原生准入配置变更及关联绑定的影响预览")
    public record Preview(
            @Schema(description = "预览的 YAML 内容") String yaml,
            @Schema(description = "关联绑定") List<String> bindings,
            @Schema(description = "是否有绑定的校验动作包含 Deny") boolean deny,
            @Schema(description = "预览标识") String previewId) {}
}
