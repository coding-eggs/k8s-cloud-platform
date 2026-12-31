package com.coding.common.components.permission;

import com.coding.common.components.jwt.PermissionAuthorityNames;

import java.util.Collection;
import java.util.Set;

/**
 * 接口级判定（spec §5.1 / 网关 spec §8.3），网关与 platform-api 共用的**纯逻辑**（不碰 servlet / reactive）：
 * 命中权限行（ANY-of PERM）＞ 豁免路径（仅需登录）＞ 默认拒绝；匿名一律拒。
 *
 * <p>为什么匿名要单独传：AnonymousAuthenticationToken.isAuthenticated() 恒为 true，调用方必须显式判掉，
 * 否则未登录可命中豁免路径（豁免 = 仅 authenticated）。
 */
public final class PermissionDecider {

    /** 判定结果。 */
    public sealed interface Decision permits Allow, Deny {
    }

    /** 表示当前权限判定通过。 */
    public record Allow() implements Decision {
    }

    /**
     * 拒绝。{@code requiredCodes} 非空 = 命中了权限行但不持码（审计要记这些码）；
     * 空 = 匿名，或「无权限行且不豁免」（启动交叉校验本不该让后者发生，没有码可记）。
     *
     * @param requiredCodes 访问所需的权限编码
     */
    public record Deny(Set<String> requiredCodes) implements Decision {
    }

    private final PermissionRegistry registry;

    public PermissionDecider(PermissionRegistry registry) {
        this.registry = registry;
    }

    /**
     * 匿名请求直接拒绝。已登录请求优先匹配权限表，未配置权限行时才检查豁免路径。
     *
     * @param service 权限表中标识目标服务的名称
     * @param method 请求的 HTTP 方法
     * @param path 路由解析后的服务内请求路径
     * @param authorities 调用者持有的权限标识，命中所需权限码中的任意一个即可通过
     * @param anonymous 当前请求是否未认证或为匿名访问
     */
    public Decision decide(String service, String method, String path,
                           Collection<String> authorities, boolean anonymous) {
        if (anonymous) {
            return new Deny(Set.of());
        }
        // 有权限行时必须命中其中一个权限码，空集合也不能回落到豁免路径。
        Set<String> required = registry.requiredCodes(service, method, path).orElse(null);
        if (required != null) {
            boolean allowed = required.stream().anyMatch(code -> authorities.contains(PermissionAuthorityNames.perm(code)));
            return allowed ? new Allow() : new Deny(required);
        }
        if (ExemptPaths.isExempt(service, path)) {
            return new Allow();
        }
        return new Deny(Set.of());
    }
}
