package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.app.AppObjectRefDTO;

import java.util.Date;
import java.util.List;
import java.util.Map;

/**
 * 一次发布。snapshot / objects 只在详情里返回；快照不含口令。
 *
 * @param releaseNo 发布版本号
 * @param type 发布类型
 * @param sourceReleaseNo 来源发布版本号
 * @param sourceAppId 来源应用标识
 * @param promotionServices 晋级涉及的服务
 * @param note 发布备注
 * @param status 发布状态
 * @param createdBy 发布创建人
 * @param createdAt 创建时间
 * @param live 是否为线上版本
 * @param snapshot 发布时的应用快照
 * @param objects 发布关联的资源对象
 */
@Schema(description = "应用发布记录及关联的快照与资源对象")
public record AppReleaseView(
        @Schema(description = "发布版本号") Integer releaseNo,
        @Schema(description = "发布类型") String type,
        @Schema(description = "来源发布版本号") Integer sourceReleaseNo,
        @Schema(description = "来源应用标识") String sourceAppId,
        @Schema(description = "晋级涉及的服务") List<String> promotionServices,
        @Schema(description = "发布备注") String note,
        @Schema(description = "发布状态") String status,
        @Schema(description = "发布创建人") String createdBy,
        @Schema(description = "创建时间") Date createdAt,
        @Schema(description = "是否为线上版本") boolean live,
        @Schema(description = "发布时的应用快照") Map<String, Object> snapshot,
        @Schema(description = "发布关联的资源对象") List<AppObjectRefDTO> objects) {
}
