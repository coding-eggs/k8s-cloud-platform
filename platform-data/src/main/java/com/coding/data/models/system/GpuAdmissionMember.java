package com.coding.data.models.system;

import lombok.Data;

/** 记录最近使用的应用身份和端口快照。端口重分配后不能通过旧端口反查新的归属。 */
@Data
public class GpuAdmissionMember {
    private String targetId;
    private Long ingressId;
    private String sourceIps;
    private String managementId;
    private Integer port;
    private String namespace;
    private String appId;
    private String serviceKey;
    private String backendService;
    private String syncState;
    private boolean revoking;
}
