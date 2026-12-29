package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.components.jwt.CachedPermissionClosureResolver;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.auth.AuthorizationTargetMapper;
import com.coding.data.mapper.auth.AuthorizationTargetMapper.Target;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** 按用户、租户、角色或权限定位受影响的授权缓存并安排失效。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AuthorizationInvalidation {
    private final AuthorizationTargetMapper targets;
    private final RedisJsonCache cache;

    /** 账号变更同时清除平台视图和调用方列出的租户视图缓存。 */
    void account(String username, List<String> tenants) {
        ArrayList<String> keys = new ArrayList<String>();
        keys.add(CachedPermissionClosureResolver.key(username, null));
        tenants.forEach(id -> keys.add(CachedPermissionClosureResolver.key(username, id)));
        schedule(keys);
    }

    void user(String userId, String tenantId) {
        String username = targets.username(userId);
        if (username != null) {
            // 只清理指定身份范围的授权视图，租户为空时对应平台视图。
            schedule(List.of(CachedPermissionClosureResolver.key(username, tenantId)));
        }
    }

    void tenant(String id) {
        // 从成员关系取出受影响的用户和租户，按授权缓存键去重。
        ArrayList<String> keys = new ArrayList<>(keysOf(targets.members(id)));
        // 代管鉴权单独读取租户启用状态，这个缓存键也要失效。
        keys.add(CachedPermissionClosureResolver.tenantKey(id));
        // 同一批键在事务提交后清理，未启用事务同步时立即清理。
        schedule(keys);
    }

    // 通过角色查出持有人，只清理受影响的授权视图。
    void role(String id) { schedule(keysOf(targets.holders(id, null))); }
    // 通过权限点反查持有人，合并经多个角色获得该权限的重复缓存键。
    void permission(String id) { schedule(keysOf(targets.holders(null, id))); }

    private static List<String> keysOf(List<Target> affected) {
        return affected.stream().map(t -> CachedPermissionClosureResolver.key(t.username(), t.tenantId()))
                .distinct().toList();
    }

    /** 启用事务同步时仅在提交后清缓存，回滚不触发。没有事务同步时立即清理。 */
    private void schedule(List<String> keys) {
        if (keys.isEmpty()) {
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            evict(keys, true);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override public void afterCommit() { evict(keys, true); }
        });
    }

    private void evict(List<String> keys, boolean retry) {
        try {
            cache.evict(keys);
        } catch (RuntimeException failure) {
            log.error("授权缓存失效失败 count={} retry={}", keys.size(), retry, FailureDiagnostics.diagnostic(failure));
            // 首次失败后延迟两秒重试同一批键，第二次失败只记录日志。
            if (retry) {
                CompletableFuture.delayedExecutor(2, TimeUnit.SECONDS).execute(() -> evict(keys, false));
            }
        }
    }
}
