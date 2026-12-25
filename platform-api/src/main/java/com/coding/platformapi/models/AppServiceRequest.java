package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** 服务配置的入参（create / update / remove 共用）。serviceKey 创建后不可改，update 只用它定位。 */
@Schema(description = "应用服务的创建、更新或移除参数")
@Data
public class AppServiceRequest {

    @Schema(description = "应用标识")
    private String appId;

    @Schema(description = "租户标识")
    private String tenantId;

    @Schema(description = "服务键")
    private String serviceKey;

    /** 期望配置：imageRepo、imageTag、port、replicas、env 等，见 AppServiceDesired */
    @Schema(description = "服务期望配置，包括镜像、端口、副本数、环境变量等")
    private Map<String, Object> desired;

    /** 读到的 version，更新时必须一致（乐观锁） */
    @Schema(description = "读到的 version，更新时必须一致（乐观锁）")
    private Integer version;

    /** Explicitly allocate a copied service's target entry port. */
    @Schema(description = "是否显式为复制的服务分配目标入口端口")
    private Boolean confirmEntryPort;
}
