package com.coding.platformapi.services;

import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 通过独立 Bean 的事务代理写入权限行，更新和软删除还会登记提交后的授权缓存清理。
 * {@link PermissionService} 在写入返回后另行刷新本地规则，刷新失败不能回滚已提交的写入。
 */
@Service
@RequiredArgsConstructor
class PermissionRowWriter {

    private final PlatformPermissionMapper permMapper;
    private final AuthorizationInvalidation invalidation;

    @Transactional
    void insert(PlatformPermission row) {
        permMapper.insert(row);
    }

    @Transactional
    void update(PlatformPermission row) {
        permMapper.updateByPrimaryKeySelective(row);
        // 在更新事务内登记受影响的授权缓存键，提交后再清理。
        invalidation.permission(row.getId());
    }

    @Transactional
    void softDelete(String id) {
        permMapper.softDeleteById(id);
        // 软删除后按权限点 ID 查找受影响的授权视图，回滚时不清理缓存。
        invalidation.permission(id);
    }
}
