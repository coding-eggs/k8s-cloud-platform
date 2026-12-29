package com.coding.common.components.permission;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证同一接口多个权限码的匹配方式。 */
class PermissionRegistryTest {

    private PermissionRegistry reg() {
        return new PermissionRegistry(List.of(
                new PermissionRegistry.Rule("platform-api", "POST", "/tenant/member/add", "tenant:member:manage"),
                new PermissionRegistry.Rule("platform-api", "POST", "/tenant/member/add", "platform:member:manage"),
                new PermissionRegistry.Rule("platform-api", "POST", "/tenant/create", "platform:tenant:provision")
        ));
    }

    @Test
    void any_of_multiple_codes_for_same_url() {
        assertThat(reg().requiredCodes("platform-api", "POST", "/tenant/member/add"))
                .contains(Set.of("tenant:member:manage", "platform:member:manage"));
    }

    @Test
    void no_rule_returns_empty() {
        assertThat(reg().requiredCodes("platform-api", "POST", "/tenant/member/add")).isPresent();
        assertThat(reg().requiredCodes("platform-api", "GET", "/anything")).isEmpty();
    }

    /** 两端点权限完全相同才允许合并响应，部分重合和两边都未配置均不能通过。 */
    @Test
    void sharedCodesRequireEqualNonemptySetsUnderRuntimeMatching() {
        PermissionRegistry registry = new PermissionRegistry(List.of(
                new PermissionRegistry.Rule("platform-api", "post", "/tenant/**", "tenant:read"),
                new PermissionRegistry.Rule("platform-api", "POST", "/tenant/a", "platform:read"),
                new PermissionRegistry.Rule("platform-api", "POST", "/tenant/b", "platform:read"),
                new PermissionRegistry.Rule("platform-api", "*", "/tenant/a", "tenant:other"),
                new PermissionRegistry.Rule("platform-auth", "POST", "/tenant/b", "platform:other")));

        assertThat(registry.sharedRequiredCodes("platform-api", "POST", "/tenant/a", "/tenant/b"))
                .contains(Set.of("tenant:read", "platform:read"));
        assertThat(registry.sharedRequiredCodes("platform-api", "POST", "/tenant/a", "/tenant/c")).isEmpty();
        assertThat(registry.sharedRequiredCodes("platform-api", "POST", "/tenant/a", "/other")).isEmpty();
        assertThat(registry.sharedRequiredCodes("platform-api", "GET", "/tenant/a", "/tenant/b")).isEmpty();
    }

    @Test
    void method_is_case_insensitive() {
        assertThat(reg().requiredCodes("platform-api", "post", "/tenant/create"))
                .contains(Set.of("platform:tenant:provision"));
    }

    @Test
    void ant_wildcard_pattern_matches_deeper_paths() {
        PermissionRegistry reg = new PermissionRegistry(List.of(
                new PermissionRegistry.Rule("platform-api", "POST", "/tenant/**", "tenant:any")));
        assertThat(reg.requiredCodes("platform-api", "POST", "/tenant/member/add"))
                .contains(Set.of("tenant:any"));
        assertThat(reg.requiredCodes("platform-api", "POST", "/tenant/create"))
                .contains(Set.of("tenant:any"));
        assertThat(reg.requiredCodes("platform-api", "POST", "/role/list")).isEmpty();
    }

    @Test
    void replace_rules_atomically_swaps_snapshot() {
        PermissionRegistry reg = reg();
        List<PermissionRegistry.Rule> before = reg.rules(); // 换表前拿到的引用
        reg.replaceRules(List.of(new PermissionRegistry.Rule("platform-api", "GET", "/new/**", "platform:new")));
        // 新快照整体生效：新规则命中、旧规则消失（读方只看到整旧或整新，不混合）
        assertThat(reg.requiredCodes("platform-api", "GET", "/new/x")).contains(Set.of("platform:new"));
        assertThat(reg.requiredCodes("platform-api", "POST", "/tenant/create")).isEmpty();
        // 换表前的不可变引用不受影响
        assertThat(before).hasSize(3);
    }

    @Test
    void replace_rules_accepts_empty_collection() {
        PermissionRegistry reg = reg();
        reg.replaceRules(List.of());
        assertThat(reg.rules()).isEmpty();
        assertThat(reg.requiredCodes("platform-api", "POST", "/tenant/member/add")).isEmpty();
    }
}
