package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionCrossCheck;
import com.coding.common.components.permission.PermissionCrossCheck.Endpoint;
import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.List;

/** 校验本服务的 MVC 端点覆盖，串行更新当前 API 实例的整份权限规则。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PermissionRuleReloader {

    private static final String INTERVAL = "${platform.permissions.reload-interval:60s}";

    private final PlatformPermissionMapper mapper;
    private final PermissionRegistry registry;
    private final RequestMappingHandlerMapping requestMappingHandlerMapping;

    /** 写前只校验候选行，未提交的变更不能进入运行时规则。 */
    public void validate(List<PlatformPermission> rows) {
        PermissionRegistry candidate = PermissionRegistryFactory.fromActiveRows(rows);
        // 只检查本服务当前注册的端点，保留豁免路径和多权限码任选其一的判据。
        assertCovered(candidate, MvcEndpoints.live(requestMappingHandlerMapping));
    }

    /** 手动重载时向调用方报告失败。锁覆盖读取到替换的全过程，避免慢查询用旧结果覆盖新规则。 */
    public synchronized void reload() {
        // 校验与替换使用同一次查询的快照，读取、转换或校验失败时不触碰旧表。
        PermissionRegistry candidate = PermissionRegistryFactory.fromActiveRows(mapper.selectAllActive());
        List<Endpoint> endpoints = MvcEndpoints.live(requestMappingHandlerMapping);
        assertCovered(candidate, endpoints);
        if (registry.rules().equals(candidate.rules())) {
            return;
        }
        // 仅在反查未匹配规则时补入终端握手路径，与启动告警口径一致，保留原有 MVC 覆盖校验。
        int ghosts = PermissionCrossCheck.ghostRules(
                PlatformServices.API, MvcEndpoints.withPodTerminals(endpoints), candidate).size();
        if (ghosts > 0) {
            log.warn("[RBAC] 有 {} 条 API 权限规则未匹配到已注册端点", ghosts);
        }
        registry.replaceRules(candidate.rules());
        log.info("[RBAC] 本地权限规则已更新，共 {} 条", candidate.rules().size());
    }

    /** 提交后、接收广播和定时刷新均只尝试更新本地。读库失败时保留上次快照并等待下一次刷新。 */
    @Scheduled(initialDelayString = INTERVAL, fixedDelayString = INTERVAL)
    public boolean tryReload() {
        try {
            reload();
            return true;
        } catch (RuntimeException failure) {
            log.error("[RBAC] 本地权限规则刷新失败，保留原规则并等待定时刷新", FailureDiagnostics.diagnostic(failure));
            return false;
        }
    }

    private static void assertCovered(PermissionRegistry candidate, List<Endpoint> endpoints) {
        // 未覆盖的非豁免端点沿用原业务码和提示，阻止写入或替换。
        List<Endpoint> gaps = PermissionCrossCheck.uncoveredEndpoints(PlatformServices.API, endpoints, candidate);
        if (!gaps.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.PERMISSION_ENDPOINT_UNCOVERED,
                    "操作会使以下端点失去权限覆盖: " + gaps);
        }
    }
}
