package com.coding.common.models.k8s.dto;

import com.coding.common.models.app.AppEventDTO;
import java.util.List;

/**
 * 当前对象及其控制器所拥有的子对象的事件。
 *
 * @param events 资源事件
 * @param notices 诊断提示
 */
public record ObjectDiagnostics(List<AppEventDTO> events, List<String> notices) {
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
    public record Query(String tenantId, String clusterId, String namespace, String kind, String name, String uid) {}
}
