package com.coding.platformapi.services;

import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.security.NamespaceOwnership;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformApplication;

/** 应用归属校验。租户视图核对有效分配 ID 和空间 UID。平台视图由上层校验管理权限。 */
final class AppGuard {

    private AppGuard() {
    }

    static PlatformApplication require(PlatformApplicationMapper apps, String appId, String tenantId) {
        PlatformApplication row = appId == null ? null : tenantId == null
                ? apps.selectById(appId) : apps.selectAccessibleById(appId, tenantId);
        // 应用不存在、已删除或不属于当前租户时，统一返回 APP_NOT_FOUND。
        if (row == null || row.getDeletedAt() != null
                || (tenantId != null && !tenantId.equals(row.getTenantId()))) {
            throw new CloudPlatformException(EnumResponseType.APP_NOT_FOUND);
        }
        // 未指定租户时额外核对命名空间分配和 UID，核对通过后登记实际的审计目标。
        checkOwnership(apps, row, tenantId);
        return row;
    }

    static void checkOwnership(PlatformApplicationMapper apps, PlatformApplication row, String tenantId) {
        if (tenantId == null && apps.ownershipConflict(row)) {
            throw NamespaceOwnership.mismatch();
        }
        AuditTrail.target(row.getTenantId(),row.getClusterId(),row.getNamespace());
    }
}
