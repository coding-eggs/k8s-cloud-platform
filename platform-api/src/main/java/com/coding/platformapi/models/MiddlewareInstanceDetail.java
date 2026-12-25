package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import lombok.Data;

import java.util.Map;

/** 实例详情页的聚合结果：台账 + 规格 + 连接方式 + 集群里的实时对象。 */
@Schema(description = "中间件实例配置、连接信息与实时状态")
@Data
public class MiddlewareInstanceDetail {

    @Schema(description = "中间件实例信息")
    private PlatformMiddlewareInstance instance;

    /** 创建时记录的规格（spec_json 解析后的 map） */
    @Schema(description = "创建时记录的规格（spec_json 解析后的 map）")
    private Map<String, Object> spec;

    @Schema(description = "连接信息")
    private MiddlewareConnectionDTO connection;

    /** 集群里读不到（集群不可用等）时为 null，原因见 liveError */
    @Schema(description = "集群里读不到（集群不可用等）时为 null，原因见 liveError")
    private MiddlewareInstanceLiveDTO live;

    @Schema(description = "读取实时状态时的错误")
    private String liveError;
}
