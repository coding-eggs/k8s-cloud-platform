package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.components.jwt.CachedPermissionClosureResolver;
import com.coding.data.mapper.auth.AuthorizationTargetMapper;
import com.coding.data.mapper.auth.AuthorizationTargetMapper.Target;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import java.util.List;
import static org.mockito.Mockito.*;

/** 验证授权缓存失效的事务时机和影响范围。 */
class AuthorizationInvalidationTest {
    private final RedisJsonCache cache = mock();
    private final AuthorizationTargetMapper targets = mock();
    private final AuthorizationInvalidation invalidation = new AuthorizationInvalidation(targets, cache);

    @Test void onlyEvictAfterCommitAndOnlyTheAffectedTenant() {
        when(targets.username("u")).thenReturn("alice");
        TransactionSynchronizationManager.initSynchronization();
        try {
            invalidation.user("u", "movie");
            verifyNoInteractions(cache);
            TransactionSynchronizationManager.getSynchronizations().forEach(TransactionSynchronization::afterCommit);
            verify(cache).evict(List.of(CachedPermissionClosureResolver.key("alice", "movie")));
            verifyNoMoreInteractions(cache);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test void rollbackDoesNotEvict() {
        TransactionSynchronizationManager.initSynchronization();
        try {
            invalidation.account("alice", List.of("movie", "test"));
            TransactionSynchronizationManager.getSynchronizations().forEach(
                    s -> s.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK));
            verifyNoInteractions(cache);
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    @Test void revokeEveryAffectedRoleHolder() {
        when(targets.holders("role", null)).thenReturn(List.of(new Target("alice", "movie"), new Target("bob", "test")));
        invalidation.role("role");
        verify(cache).evict(List.of(CachedPermissionClosureResolver.key("alice", "movie"),
                CachedPermissionClosureResolver.key("bob", "test")));
        verifyNoMoreInteractions(cache);
    }
    @Test void disablingTenantInvalidatesBothMembersAndDelegatedOperators() {
        when(targets.members("movie")).thenReturn(List.of(new Target("alice", "movie")));
        invalidation.tenant("movie");
        verify(cache).evict(List.of(CachedPermissionClosureResolver.key("alice", "movie"),
                CachedPermissionClosureResolver.tenantKey("movie")));
    }
}
