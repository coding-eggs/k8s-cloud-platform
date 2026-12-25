package com.coding.common.models.k8s.dto;

import com.coding.common.models.app.AppEventDTO;
import java.util.List;

/** 当前对象及其控制器所拥有的子对象的事件。 */
public record ObjectDiagnostics(List<AppEventDTO> events, List<String> notices) {
    /** 指定诊断对象的查询条件。 */
    public record Query(String tenantId, String clusterId, String namespace, String kind, String name, String uid) {}
}
