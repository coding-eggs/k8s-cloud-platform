package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.platformapi.models.PermissionGroup;
import com.coding.platformapi.models.PermissionMatchRequest;
import com.coding.platformapi.models.PermissionMatchResponse;
import com.coding.platformapi.models.PermissionPointRequest;
import com.coding.platformapi.models.PermissionRuleView;
import com.coding.common.components.permission.PermissionCrossCheck;
import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.platformapi.security.MvcEndpoints;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 权限点管理（CRUD + 热加载）。
 *
 * <p>安全线（fail-closed）：每个写操作在 DB 写入<b>前</b>，用内存候选规则集
 * （当前 active 行 ± 本次变更）对照活端点跑与启动期同款的交叉校验——会制造裸端点即拒绝、零写入；
 * 通过后才写库，且提交后重读 {@code selectAllActive()} 原子换表（{@link PermissionRegistry#replaceRules}），
 * DB 与运行时规则不漂移。并发双管理员同时编辑的竞态在本平台规模下可接受（文档注明）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PermissionService {

    private static final Set<String> DOMAINS = Set.of("API", "K8S", "Page");
    /**API 域动作 = HTTP 方法（表驱动授权把 action 直接当 method 匹配，故只能是动词） */
    private static final Set<String> API_ACTIONS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "*");
    /**Page 域动作 = 前端路由的可见性动词 VIEW，与 HTTP 无关（不进 URL 规则表，见 rulesOf 的 domain 过滤）。
     // ⚠️ 必须大写：validateFields 先 toUpperCase 再比对；DB 里也统一大写（与 API 域行一致） */
    private static final Set<String> PAGE_ACTIONS = Set.of("VIEW");
    /** 按 URL 反查接受的请求方法（与运行时可命中的动词一致；* 不是运行时通配，故不接受）。 */
    private static final Set<String> MATCH_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH");
    private static final int MAX_MATCH_PATH_LENGTH = 2048;

    private final PlatformPermissionMapper permMapper;
    private final PermissionRowWriter writer;
    private final PermissionRegistry registry;
    private final RequestMappingHandlerMapping requestMappingHandlerMapping;

    /** 权限点目录。 */
    public List<PlatformPermission> list() {
        return permMapper.selectAllActive();
    }

    /**
     * 权限点目录：同一 code 的全部规则行聚成一组（/permission/catalog）。
     *
     * <p>顺序是契约：组按 domain → code 升序，组内按 resource → action 升序。
     * 前端依赖它做稳定的折叠列表，不能交给 DB 的隐式行序。
     * 行 id 与说明原样带出 —— 编辑/删除仍按行进行。
     */
    public List<PermissionGroup> catalog() {
        return groupRows(permMapper.selectAllActive());
    }

    /**
     * 按 URL 反查：给定**实际请求**的方法与路径，返回覆盖它的规则行（按 code 分组）。
     *
     * <p>判据只此一处：{@link PermissionRegistry#runtimeMatches}，与运行时鉴权
     * {@link PermissionRegistry#requiredCodes} 同源 —— 反查若比真实放行更宽松，排障时就会误导。
     * 只扫 API 域行；Page/K8S 域不参与 URL 匹配。
     */
    public PermissionMatchResponse match(PermissionMatchRequest req) {
        String method = trimToEmpty(req.getMethod()).toUpperCase();
        if (!MATCH_METHODS.contains(method)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "方法须为 GET / POST / PUT / DELETE / PATCH");
        }
        String path = trimToEmpty(req.getPath());
        if (!path.startsWith("/")) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "路径须以 / 开头（可粘贴完整 URL，由前端取出 pathname）");
        }
        if (path.length() > MAX_MATCH_PATH_LENGTH) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "路径长度不能超过 " + MAX_MATCH_PATH_LENGTH);
        }

        List<PlatformPermission> matched = permMapper.selectAllActive().stream()
                .filter(p -> "API".equals(p.getDomain()))
                .filter(p -> p.getAction() != null && p.getResource() != null)
                // 反查的是 platform-api 的 URL：只看本服务的行（同一路径在 auth 里是另一个端点）
                .filter(p -> registry.runtimeMatches(
                        PermissionRegistry.Rule.from(p), PlatformServices.API, method, path))
                .toList();

        List<PermissionGroup> groups = groupRows(matched);
        int totalRules = groups.stream().mapToInt(g -> g.rules().size()).sum();
        return new PermissionMatchResponse(method, path, totalRules, groups);
    }

    /** 目录分组：组按 domain → code，组内按 resource → action。两处读接口共用，顺序是前端契约。 */
    private static List<PermissionGroup> groupRows(List<PlatformPermission> rows) {
        Map<GroupKey, List<PlatformPermission>> byGroup = new LinkedHashMap<>();
        for (PlatformPermission p : rows) {
            byGroup.computeIfAbsent(new GroupKey(p.getDomain(), p.getCode()), k -> new ArrayList<>()).add(p);
        }

        List<PermissionGroup> groups = new ArrayList<>(byGroup.size());
        for (Map.Entry<GroupKey, List<PlatformPermission>> e : byGroup.entrySet()) {
            List<PermissionRuleView> rules = e.getValue().stream()
                    .sorted(Comparator.comparing(PlatformPermission::getResource, Comparator.nullsFirst(String::compareTo))
                            .thenComparing(PlatformPermission::getAction, Comparator.nullsFirst(String::compareTo)))
                    .map(p -> new PermissionRuleView(p.getId(), p.getResource(), p.getAction(), p.getDescription()))
                    .toList();
            groups.add(new PermissionGroup(e.getKey().code(), e.getKey().domain(), rules));
        }
        groups.sort(Comparator.comparing(PermissionGroup::domain, Comparator.nullsFirst(String::compareTo))
                .thenComparing(PermissionGroup::code, Comparator.nullsFirst(String::compareTo)));
        return groups;
    }

    /**
     * 目录分组键：code 不唯一，但同一个 code 不应跨域；按 (domain, code) 分组以防脏数据把两域混在一起。
     *
     * @param domain 权限域
     * @param code 权限编码
     */
    private record GroupKey(String domain, String code) {
    }

    /** 新增权限定义。 */
    public PlatformPermission create(PermissionPointRequest req) {
        validateFields(req);
        PlatformPermission row = toRow(ULIDGenerator.generateULID(), new Date(), req);
        assertCoversAllEndpoints(withCandidate(permMapper.selectAllActive(), null, row));
        writer.insert(row); // 单行事务，返回即提交
        applyToRuntime();
        return row;
    }

    /** 变更现有权限定义。 */
    public boolean update(PermissionPointRequest req) {
        validateFields(req);
        PlatformPermission existing = requireOwnRow(req.getId());
        PlatformPermission merged = toRow(existing.getId(), existing.getCreatedAt(), req);
        assertCoversAllEndpoints(withCandidate(permMapper.selectAllActive(), existing.getId(), merged));
        writer.update(merged);
        applyToRuntime();
        // 从 API 域移出也会改变接口权限规则，因此返回值同时考虑修改前后的域。
        return "API".equals(existing.getDomain()) || "API".equals(merged.getDomain());
    }

    /** 删除指定权限定义。 */
    public boolean delete(String id) {
        PlatformPermission existing = requireOwnRow(id);
        assertCoversAllEndpoints(withCandidate(permMapper.selectAllActive(), id, null));
        writer.softDelete(id);
        applyToRuntime();
        return "API".equals(existing.getDomain());
    }

    /** 显式重载（D3）：SQL 直接改库后把运行时对齐——重读 DB → 裸端点校验 → 换表。 */
    public void reload() {
        assertCoversAllEndpoints(permMapper.selectAllActive());
        applyToRuntime();
    }

    /** 写前裸端点校验：候选规则集跑与启动 Runner 同款交叉校验，有缺口即拒绝（零写入）。 */
    private void assertCoversAllEndpoints(List<PlatformPermission> candidate) {
        PermissionRegistry candidateReg = new PermissionRegistry(rulesOf(candidate));
        List<PermissionCrossCheck.Endpoint> gaps = PermissionCrossCheck.uncoveredEndpoints(PlatformServices.API,
                MvcEndpoints.live(requestMappingHandlerMapping), candidateReg);
        if (!gaps.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.PERMISSION_ENDPOINT_UNCOVERED,
                    "操作会使以下端点失去权限覆盖: " + gaps);
        }
    }

    /** 提交后重读 DB 并原子换表（读方见整旧或整新快照），幽灵规则 WARN 与启动期同口径。 */
    private void applyToRuntime() {
        List<PermissionRegistry.Rule> rules = rulesOf(permMapper.selectAllActive());
        registry.replaceRules(rules);
        List<PermissionRegistry.Rule> ghosts = PermissionCrossCheck.ghostRules(PlatformServices.API,
                MvcEndpoints.live(requestMappingHandlerMapping), registry);
        if (!ghosts.isEmpty()) {
            log.warn("[RBAC] 以下权限行匹配不到任何已注册 endpoint（幽灵行，不影响运行；"
                    + "计划端点可暂时保留，已删除/改名的须清理）: {}", ghosts);
        }
        log.info("[RBAC] 授权规则已热加载：{} 条 API 规则", rules.size());
    }

    /** 候选规则集 = 当前 active 行 ± 本次变更（update 替换目标行；delete 移除目标行；create 追加）。 */
    private static List<PlatformPermission> withCandidate(List<PlatformPermission> current,
                                                          String replaceId, PlatformPermission newRow) {
        List<PlatformPermission> candidate = new ArrayList<>(current);
        if (replaceId != null) {
            for (int i = 0; i < candidate.size(); i++) {
                if (candidate.get(i).getId().equals(replaceId)) {
                    if (newRow == null) {
                        candidate.remove(i); // delete：移除目标行
                    }
                    else {
                        candidate.set(i, newRow); // update：替换目标行
                    }
                }
            }
        } else if (newRow != null) {
            candidate.add(newRow);
        }
        return candidate;
    }

    /** 与 PermissionRegistryFactory 同口径：仅 API 域、本服务（platform-api）的行进规则。 */
    private static List<PermissionRegistry.Rule> rulesOf(List<PlatformPermission> rows) {
        return rows.stream()
                .filter(p -> "API".equals(p.getDomain()))
                .map(PermissionRegistry.Rule::from)
                .filter(r -> PlatformServices.API.equals(r.service()))
                .toList();
    }

    /** 校验权限定义中的字段组合。 */
    private void validateFields(PermissionPointRequest req) {
        String code = trimToEmpty(req.getCode());
        if (code.isEmpty() || !(code.startsWith("platform:") || code.startsWith("tenant:"))) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "权限码必填且须以 platform: 或 tenant: 开头");
        }
        if (!DOMAINS.contains(req.getDomain())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "权限域须为 API / K8S / Page");
        }
        String action = trimToEmpty(req.getAction()).toUpperCase();
        Set<String> allowed = "Page".equals(req.getDomain()) ? PAGE_ACTIONS : API_ACTIONS;
        if (!allowed.contains(action)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "Page 域动作须为 view；API/K8S 域动作须为 GET / POST / PUT / DELETE / PATCH / *");
        }
        String resource = trimToEmpty(req.getResource());
        if (resource.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "资源（API 域为 URL 模式 / Page 域为前端路由 path）必填");
        }
        if ("API".equals(req.getDomain()) && !resource.startsWith("/")) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "API 域 URL 模式须以 / 开头（支持 Ant 通配，如 /xxx/**）");
        }
        if ("Page".equals(req.getDomain()) && !resource.startsWith("/")) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "Page 域 resource 须为前端路由 path（以 / 开头，如 /resources/workloads）");
        }
    }

    /**
     * 只有本服务（platform-api）的行可在这里改删。其它服务（如 platform-auth 的 /internal/**）的行，
     * 写前裸端点校验看不到那边的端点：删错一行网关即对该接口全拒，且 auth 下次重启自检拒启（登录服务整体不可用）。
     * 那些行随迁移走。
     */
    private PlatformPermission requireOwnRow(String id) {
        PlatformPermission p = requireActive(id);
        String service = p.getService();
        if (StringUtils.hasText(service) && !PlatformServices.API.equals(service)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "该权限点属于 " + service + "，不能在此修改或删除（随迁移维护）: " + id);
        }
        return p;
    }

    private PlatformPermission requireActive(String id) {
        if (!StringUtils.hasText(id)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "权限点 id 必填");
        }
        PlatformPermission p = permMapper.selectByPrimaryKey(id); // XML 已过滤 deleted_at is null
        if (p == null) {
            throw new CloudPlatformException(EnumResponseType.PERMISSION_NOT_FOUND, "权限点不存在或已删除: " + id);
        }
        return p;
    }

    private static PlatformPermission toRow(String id, Date createdAt, PermissionPointRequest req) {
        PlatformPermission p = new PlatformPermission();
        p.setId(id);
        p.setDomain(req.getDomain());
        p.setResource(req.getResource().trim());
        p.setAction(req.getAction().trim().toUpperCase());
        p.setCode(req.getCode().trim());
        p.setDescription(StringUtils.hasText(req.getDescription()) ? req.getDescription().trim() : null);
        p.setCreatedAt(createdAt);
        return p;
    }

    private static String trimToEmpty(String s) {
        return s == null ? "" : s.trim();
    }
}
