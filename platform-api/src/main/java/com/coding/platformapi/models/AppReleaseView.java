package com.coding.platformapi.models;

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
public record AppReleaseView(Integer releaseNo, String type, Integer sourceReleaseNo, String sourceAppId,
                             List<String> promotionServices, String note, String status,
                             String createdBy, Date createdAt, boolean live,
                             Map<String, Object> snapshot, List<AppObjectRefDTO> objects) {
}
