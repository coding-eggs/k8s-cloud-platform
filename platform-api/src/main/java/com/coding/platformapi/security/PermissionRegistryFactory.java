package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;

/**
 * 启动时从 platform_permission 表加载 API 域、**service=platform-api** 的权限点，构建 {@link PermissionRegistry}。
 * 只装本服务的行：别的服务（auth 的 /internal/**）的行若混进来，交叉校验会把它们当幽灵行。
 * 表的列映射：resource → URL pattern，action → HTTP method，code → 权限 code。
 */
@Slf4j
@Configuration
@RequiredArgsConstructor
public class PermissionRegistryFactory {

    private final PlatformPermissionMapper permissionMapper;

    /** 创建端点与权限码的映射表。 */
    @Bean
    public PermissionRegistry permissionRegistry() {
        // 启动读取失败仍中断初始化，不能用空规则继续启动。
        PermissionRegistry registry = fromActiveRows(permissionMapper.selectAllActive());
        log.info("PermissionRegistry loaded {} API rules", registry.rules().size());
        return registry;
    }

    /** 启动、写前校验、运行时刷新及租户明细复核共用同一套服务和权限域筛选。 */
    public static PermissionRegistry fromActiveRows(List<PlatformPermission> rows) {
        List<PermissionRegistry.Rule> rules = rows.stream()
                .filter(p -> "API".equals(p.getDomain()))
                .map(PermissionRegistry.Rule::from)
                .filter(r -> PlatformServices.API.equals(r.service()))
                .toList();
        return new PermissionRegistry(rules);
    }
}
