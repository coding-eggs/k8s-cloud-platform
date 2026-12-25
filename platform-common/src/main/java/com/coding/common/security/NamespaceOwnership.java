package com.coding.common.security;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.models.auth.PlatformTenantNamespace;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.util.StringUtils;

/** 平台代管包含失效和回收中的分配。只有查询成功且确实没有记录才属于平台空间。 */
public final class NamespaceOwnership {
    public static final String LABEL = "platform.ackcp.cloud/allocation-id";
    private NamespaceOwnership() {}

    /** 核对命名空间的资源归属。 */
    public static PlatformTenantNamespace verify(List<PlatformTenantNamespace> rows, String supplied,
                                                  Supplier<String> liveUid) {
        if (rows == null || rows.size() > 1) {
            throw mismatch();
        }
        if (rows.isEmpty()) {
            if (StringUtils.hasText(supplied)) {
                throw mismatch();
            }
            return null;
        }
        PlatformTenantNamespace row = rows.getFirst();
        // 先核对分配记录的归属，再检查调用方显式指定的租户是否一致。
        if (!StringUtils.hasText(row.getTenantId()) || !StringUtils.hasText(row.getId())
                || (StringUtils.hasText(supplied) && !supplied.equals(row.getTenantId()))
                || !StringUtils.hasText(row.getNamespaceUid()) || !row.getNamespaceUid().equals(liveUid.get())) {
            throw mismatch();
        }
        return row;
    }

    /** 判定命名空间身份或归属是否与预期不符。 */
    public static CloudPlatformException mismatch() {
        return new CloudPlatformException(EnumResponseType.TENANT_MISMATCH,
                "无法确认命名空间归属，或分配与当前空间不一致。请刷新后核对租户和空间 UID");
    }
}
