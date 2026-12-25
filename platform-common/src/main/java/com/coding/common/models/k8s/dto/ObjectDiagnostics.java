package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.app.AppEventDTO;
import java.util.List;

/**
 * 当前对象及其控制器所拥有的子对象的事件。
 *
 * @param events 资源事件
 * @param notices 诊断提示
 */
@Schema(description = "目标资源及其控制器所管理对象的事件与诊断提示")
public record ObjectDiagnostics(
        @Schema(description = "资源事件") List<AppEventDTO> events,
        @Schema(description = "诊断提示") List<String> notices) {
    /**
     * 指定诊断对象的查询条件。
     *
     * @param tenantId 租户标识
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param kind 资源类型
     * @param name 资源名称
     * @param uid 资源 UID
     */
    @Schema(name = "ObjectDiagnosticsQuery", description = "按资源类型、名称和身份定位诊断对象的查询条件")
    public record Query(
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "资源类型") String kind,
            @Schema(description = "资源名称") String name,
            @Schema(description = "资源 UID") String uid) {}
}
