package com.coding.platformapi.services;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.platformapi.models.PermissionCreated;
import com.coding.platformapi.models.PermissionGroup;
import com.coding.platformapi.models.PermissionMatchRequest;
import com.coding.platformapi.models.PermissionMatchResponse;
import com.coding.platformapi.models.PermissionPointRequest;
import com.coding.platformapi.models.PermissionRefresh;
import com.coding.platformapi.models.PermissionRuleView;
import com.coding.platformapi.security.PermissionRuleNotifications;
import com.coding.platformapi.security.PermissionRuleReloader;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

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
 * <p>写前以本次变更构造候选规则，若无法覆盖已注册端点则拒绝写入。
 * 写事务提交后单独处理本地刷新和两类通知，补偿中的操作仍返回已提交结果。
 */
@Service
@RequiredArgsConstructor
public class PermissionService {

    private static final Set<String> DOMAINS = Set.of("API", "K8S", "Page");
    /**API 域动作 = HTTP 方法（表驱动授权把 action 直接当 method 匹配，故只能是动词） */
    private static final Set<String> API_ACTIONS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH", "*");
    /** Page 域的 VIEW 只控制前端路由可见性，不参与 URL 规则匹配。 */
    private static final Set<String> PAGE_ACTIONS = Set.of("VIEW");
    /** 按 URL 反查接受的请求方法（与运行时可命中的动词一致；* 不是运行时通配，故不接受）。 */
    private static final Set<String> MATCH_METHODS = Set.of("GET", "POST", "PUT", "DELETE", "PATCH");
    private static final int MAX_MATCH_PATH_LENGTH = 2048;

    private final PlatformPermissionMapper permMapper;
    private final PermissionRowWriter writer;
    private final PermissionRegistry registry;
    private final PermissionRuleReloader reloader;
    private final PermissionRuleNotifications notifications;

    /** 权限点目录。 */
    public List<PlatformPermission> list() {
        return permMapper.selectAllActive();
    }

    /**
     * 权限点目录按权限域和权限码分组，供 {@code /permission/catalog} 使用。
     *
     * <p>顺序是契约：组按 domain → code 升序，组内按 resource → action 升序。
     * 前端依赖它做稳定的折叠列表，不能交给 DB 的隐式行序。
     * 行 id 与说明原样带出 —— 编辑/删除仍按行进行。
     */
    public List<PermissionGroup> catalog() {
        // 目录展示所有有效权限行，按权限域和编码分组，保留每条规则的行标识。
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
    public PermissionCreated create(PermissionPointRequest req) {
        // 按权限域校验动作和资源格式，并检查权限码前缀。
        validateFields(req);
        // 为新权限生成行标识和创建时间，候选校验和实际插入共用该记录。
        PlatformPermission row = toRow(ULIDGenerator.generateULID(), new Date(), req);
        // 先把新行加入有效权限集合，用候选规则检查当前服务的端点覆盖。
        reloader.validate(withCandidate(permMapper.selectAllActive(), null, row));
        // 覆盖校验通过后由独立的写入服务执行插入事务。
        writer.insert(row);
        // 即使提交后刷新失败，也要返回本次生成的行标识，调用方无需重复新增。
        PermissionRefresh refresh = refreshAfterCommit("API".equals(row.getDomain()));
        return new PermissionCreated(row, refresh);
    }

    /** 变更现有权限定义。 */
    public PermissionRefresh update(PermissionPointRequest req) {
        // 按目标权限域校验字段，跨域编辑使用变更后的动作和资源要求。
        validateFields(req);
        // 只允许编辑仍然有效且未归属其他服务的权限行。
        PlatformPermission existing = requireOwnRow(req.getId());
        // 沿用原行标识和创建时间，用本次提交的权限字段生成候选行。
        PlatformPermission merged = toRow(existing.getId(), existing.getCreatedAt(), req);
        // 在内存中替换原行后检查覆盖，防止旧规则掩盖本次编辑造成的缺口。
        reloader.validate(withCandidate(permMapper.selectAllActive(), existing.getId(), merged));
        // 在同一事务内写入修改并登记授权缓存失效操作。
        writer.update(merged);
        // 从 API 域移出和移入都会改变接口规则，两个方向都要刷新。
        return refreshAfterCommit("API".equals(existing.getDomain()) || "API".equals(merged.getDomain()));
    }

    /** 删除指定权限定义。 */
    public PermissionRefresh delete(String id) {
        // 核对权限行仍然有效且不属于其他服务，保留原权限域用于判断是否需要广播。
        PlatformPermission existing = requireOwnRow(id);
        // 先从候选集合移除目标行，若有端点将失去覆盖则拒绝删除。
        reloader.validate(withCandidate(permMapper.selectAllActive(), id, null));
        // 软删除和授权缓存失效登记由同一个写事务处理。
        writer.softDelete(id);
        // 删除后取不到有效行，使用写入前的权限域判断是否刷新。
        return refreshAfterCommit("API".equals(existing.getDomain()));
    }

    /** 独立写事务成功返回后才进入此处，保留写前校验和写入异常的原有处理。 */
    private PermissionRefresh refreshAfterCommit(boolean affectsApi) {
        if (!affectsApi) {
            return PermissionRefresh.NOT_REQUIRED;
        }
        // 本地重读失败也必须通知网关和其他 API 实例，不能用短路表达式跳过发布。
        boolean localReady = reloader.tryReload();
        boolean notified = notifications.publish();
        return localReady && notified ? PermissionRefresh.NOTIFIED : PermissionRefresh.PENDING;
    }

    /** 手动重载没有已提交的写操作，读取或校验失败仍抛出异常，成功后才广播。 */
    public PermissionRefresh reload() {
        reloader.reload();
        return notifications.publish() ? PermissionRefresh.NOTIFIED : PermissionRefresh.PENDING;
    }

    /** 候选规则集 = 当前 active 行 ± 本次变更（update 替换目标行；delete 移除目标行；create 追加）。 */
    private static List<PlatformPermission> withCandidate(List<PlatformPermission> current,
                                                          String replaceId, PlatformPermission newRow) {
        List<PlatformPermission> candidate = new ArrayList<>(current);
        if (replaceId == null) {
            if (newRow != null) {
                candidate.add(newRow);
            }
            return candidate;
        }
        // 只在副本上按原顺序模拟修改或删除，供写入前的覆盖检查使用。
        for (int i = 0; i < candidate.size(); i++) {
            if (!candidate.get(i).getId().equals(replaceId)) {
                continue;
            }
            if (newRow == null) {
                candidate.remove(i);
            } else {
                candidate.set(i, newRow);
            }
        }
        return candidate;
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
