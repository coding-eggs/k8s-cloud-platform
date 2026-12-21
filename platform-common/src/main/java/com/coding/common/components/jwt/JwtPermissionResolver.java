package com.coding.common.components.jwt;

import org.springframework.lang.Nullable;
import java.util.List;

@FunctionalInterface
public interface JwtPermissionResolver {
    List<String> resolve(String username, @Nullable String tenantId);

    default AuthorizationView view(String username, @Nullable String tenantId) {
        return new AuthorizationView(List.of(), resolve(username, tenantId));
    }

    static JwtPermissionResolver noop() {
        return (username, tenantId) -> List.of();
    }
}
