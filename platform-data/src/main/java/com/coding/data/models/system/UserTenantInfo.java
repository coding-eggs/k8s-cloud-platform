package com.coding.data.models.system;

import lombok.Data;

/** 表示用户关联的租户信息。 */
@Data
public class UserTenantInfo {

    private String userId;

    private String tenantId;

    private String tenantName;

    private String serviceAccount;

}
