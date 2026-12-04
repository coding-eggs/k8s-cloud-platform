package com.coding.data.models.system;

import lombok.Data;

/** 复制草稿的来源和仍需在目标环境核对的资源引用。 */
@Data
public class PlatformAppCopy {
    private String targetAppId;
    private String sourceAppId;
    private Integer sourceReleaseNo;
    private String requestId;
    private String pendingJson;
}
