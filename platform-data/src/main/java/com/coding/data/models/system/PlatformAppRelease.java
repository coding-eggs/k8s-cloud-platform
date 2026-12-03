package com.coding.data.models.system;

import lombok.Data;

import java.util.Date;

/** 应用的一次发布（表 platform_app_release）。内容不可变，只有 status / note 可更新。 */
@Data
public class PlatformAppRelease {

    private Long id;

    private String appId;

    private Integer releaseNo;

    private String snapshotJson;

    private String objectsJson;

    private String manifest;

    /** NORMAL / ROLLBACK / OFFLINE / PROMOTION / 灰度发布 */
    private String type;

    /** 回滚或跨环境晋级的来源发布号 */
    private Integer sourceReleaseNo;

    private String sourceAppId;

    /** 同一目标和已预览请求的稳定去重键 */
    private String promotionKey;

    private String promotionServices;

    private String note;

    /** RENDERED / DEPLOYED / FAILED */
    private String status;

    private String createdBy;

    private Date createdAt;
}
