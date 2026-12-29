package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.LimitRangeDTO;
import com.coding.common.models.k8s.dto.LimitRangeItemDTO;
import com.coding.common.models.k8s.dto.NamespaceDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatEntry;
import com.coding.common.models.k8s.dto.ResourcePairDTO;
import com.coding.common.models.k8s.dto.ResourceQuotaDTO;
import com.coding.common.security.NamespaceOwnership;
import com.coding.common.security.NamespaceProtection;
import com.coding.common.utils.K8sNaming;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.models.NamespaceLimitRangeUpsertRequest;
import com.coding.platformapi.models.NamespaceQuotaUpsertRequest;
import com.coding.platformapi.models.NamespaceUpsertRequest;
import com.coding.platformapi.models.NamespaceView;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 命名空间管理：K8s 命名空间（一等公民资源 {@code /namespaces}）× 分配表合并视图 + 增删改查。
 * 数据处理 / 业务规则全在本层；k8s-server 只执行 K8s 动作（列 / 取 / 建 / 改 / 删 / yaml）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class NamespaceService {

    /** 平台管理标签（managed-by 由 k8s-server 侧 converter 盖章，本层只读判定） */
    private static final String MANAGED_BY_LABEL = "app.kubernetes.io/managed-by";
    private static final String MANAGED_BY_VALUE = "k8s-cloud-platform";

    /** 平台单份约定：命名空间约束资源（配额 / 限制范围）对象名固定 default（见 QUOTA_NAME_NOT_DEFAULT） */
    private static final String SINGLE_NAME = "default";

    /** 与 k8s-core {@code CoreV1LimitRangeConverter.MODELED_TYPES} 同值（platform-api 不依赖 k8s-core，故本地重复声明，改一处需同步） */
    private static final List<String> MODELED_LIMIT_TYPES = List.of("Container", "PersistentVolumeClaim");

    /** 新建命名空间默认 LimitRange 的 Container 默认值（cpu=核、memory=字节） */
    private static final BigDecimal DEFAULT_REQUEST_CPU = new BigDecimal("0.1");
    private static final BigDecimal DEFAULT_REQUEST_MEMORY = new BigDecimal("134217728");   // 128Mi
    private static final BigDecimal DEFAULT_LIMIT_CPU = new BigDecimal("0.5");
    private static final BigDecimal DEFAULT_LIMIT_MEMORY = new BigDecimal("536870912");    // 512Mi

    private final K8sClient k8s;

    private final K8sClusterMapper clusterMapper;

    private final PlatformTenantNamespaceMapper allocationMapper;

    private final PlatformTenantMapper tenantMapper;

    /** 受保护（系统）命名空间名单：命中者拒绝一切写操作，读仍开放 */
    private final NamespaceProtectionProperties protection;

    /** ns 切片的唯一读写入口（缓存优先）；本层的 {@link #statGet} 用它取一行快照。 */
    private final NamespaceStatService statService;

    /** 命名空间 ambient 标签只在「从关到开」时要求 ambient 网格可用；清除 / none 放行 */
    private final ComponentFeatureGuard featureGuard;

    /**
     * 集群命名空间视图：K8s 列表 + 分配信息叠加（哪个租户占用了该 ns），按名字升序。
     */
    public List<NamespaceView> list(String clusterId) {
        // 排除已删除或不存在的集群，再读取其分配信息和实际命名空间。
        requireCluster(clusterId);
        // 批量取得该集群的租户分配关系，供整页空间共用。
        Map<String, AllocationInfo> allocatedTenant = allocatedTenant(clusterId);
        // 以集群实时返回的命名空间为准，按名称排序后叠加分配信息。
        return k8s.list(query(clusterId)).stream()
                .sorted(Comparator.comparing(NamespaceDTO::getName))
                .map(ns -> toView(ns, allocatedTenant))
                .toList();
    }

    /**
     * 单个命名空间视图：K8s 取 + 分配信息叠加（与 list 同加工）。
     */
    public NamespaceView get(String clusterId, String namespace) {
        requireCluster(clusterId);
        NamespaceDTO ns = k8s.get(dto(clusterId, namespace));
        if (ns == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "命名空间不存在: " + namespace);
        }
        // 用与列表相同的分配映射补充单个命名空间的归属。
        return toView(ns, allocatedTenant(clusterId));
    }

    /**
     * 命名空间 YAML（只读展示）。
     */
    public String yaml(String clusterId, String namespace) {
        requireCluster(clusterId);
        return k8s.yaml(dto(clusterId, namespace));
    }

    /**
     * 命名空间快照（含配额三档状态）：{@code platform:allocation:list}。
     * <p><b>刻意不并入 {@code /namespace/get}</b>：那条是分配页/编辑器的读取面（K8s 视图 + 分配叠加，须便宜、
     * 语义稳定）；本端点回的是**采样切片**（{@link NamespaceSnapshotDTO}）+ 配额三档，是租户概览/命名空间详情页的读取面。
     * 配额判定只在 {@link QuotaClassifier} 一处，前端不再自己按前缀判。
     */
    public NamespaceStatEntry statGet(String clusterId, String namespace) {
        // 先检查目标集群仍存在，再查询独立采样的统计快照。
        requireCluster(clusterId);
        // 平台视图按集群和空间取采样切片，不传租户过滤条件。
        NamespaceSnapshotDTO snap = statService.row(null, clusterId, namespace);
        // 缺少切片时将空统计交给统一配额判定，保留缺数与实际用量的区别。
        return new NamespaceStatEntry(clusterId, snap, QuotaClassifier.state(snap == null ? null : snap.getStat()));
    }

    /**
     * 创建命名空间：名字合法 + 不存在 → k8s create（managed-by 由 converter 盖章，本层不打）。
     */
    public NamespaceDTO create(NamespaceUpsertRequest req) {
        requireCluster(req.getClusterId());
        K8sNaming.validateRawName(req.getName(), "", "命名空间");
        if (k8s.get(dto(req.getClusterId(), req.getName())) != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST,
                    "命名空间「" + req.getName() + "」已存在");
        }
        // 新建没有原有配置，按请求的网格和地址池选项检查组件能力。
        requireComponents(req, null);
        // 由表单构建命名空间资源，后续以执行面返回值作为创建结果。
        NamespaceDTO dto = toDto(req);
        // 先创建命名空间，成功后才能在其中配置默认限制范围。
        NamespaceDTO created = k8s.create(dto);
        // 为新空间补充默认容器资源限制，已有默认规则时保留原配置。
        ensureDefaultLimitRange(req.getClusterId(), req.getName());
        log.info("集群 {} 创建命名空间 {}", req.getClusterId(), req.getName());
        return created;
    }

    /**
     * 给新建的命名空间补一份 {@code default} LimitRange（已存在则不动）。
     *
     * <p>为什么建 ns 就要有：配额一旦写了 {@code limits.*}/{@code requests.*}，K8s 要求**每个容器**都有对应
     * 资源字段；而 Operator 追加的侧车（Percona 的 {@code haproxy-init}/{@code mysql-monit} 等）不带资源，
     * 于是中间件的 Pod 永远 FailedCreate（真集群验证实锤）。LimitRange 的默认值在配额准入前生效，正好兜住这类容器。
     *
     * <p>失败只告警：没有开 limits 配额的命名空间本来就不需要它，不该让建 ns 一起回滚。
     */
    public void ensureDefaultLimitRange(String clusterId, String namespace) {
        try {
            if (k8s.get(limitRangeDto(clusterId, namespace)) != null) {
                return;
            }
            LimitRangeDTO lr = new LimitRangeDTO();
            lr.setClusterId(clusterId);
            lr.setNamespace(namespace);
            lr.setName(SINGLE_NAME);
            LimitRangeItemDTO item = new LimitRangeItemDTO();
            item.setType("Container");
            item.setDefaultRequest(resourcePair(DEFAULT_REQUEST_CPU, DEFAULT_REQUEST_MEMORY));
            item.setDefaultValue(resourcePair(DEFAULT_LIMIT_CPU, DEFAULT_LIMIT_MEMORY));
            lr.setLimits(List.of(item));
            k8s.create(lr);
            log.info("集群 {} 命名空间 {} 补默认限制范围", clusterId, namespace);
        } catch (RuntimeException e) {
            log.warn("集群 {} 命名空间 {} 补默认限制范围失败（不影响建 ns）", clusterId, namespace, FailureDiagnostics.diagnostic(e));
        }
    }

    private static ResourcePairDTO resourcePair(BigDecimal cpu, BigDecimal memory) {
        ResourcePairDTO pair = new ResourcePairDTO();
        pair.setCpu(cpu);
        pair.setMemory(memory);
        return pair;
    }

    /**
     * 更新命名空间（描述/标签）：默认全纳管，仅受保护系统 ns 不可改。
     */
    public NamespaceDTO update(NamespaceUpsertRequest req) {
        requireEditable(req.getClusterId(), req.getName());
        // 清除标签、清空地址池及普通编辑不额外读取集群。
        if (ComponentFeatureGuard.opensAmbient(req.getDataplaneMode(), null, req.getUseWaypoint(), null)
                || addsPools(req, null)) {
            // 仅在可能启用网格或新增地址池时读取实时配置，按实际差异检查组件。
            requireComponents(req, k8s.get(dto(req.getClusterId(), req.getName())));
        }
        NamespaceDTO dto = toDto(req);
        NamespaceDTO updated = k8s.update(dto);
        log.info("集群 {} 更新命名空间 {}", req.getClusterId(), req.getName());
        return updated;
    }

    /**
     * 删除命名空间：非受保护系统 ns 且未分配给任何租户。
     */
    public void delete(String clusterId, String namespace) {
        requireEditable(clusterId, namespace);
        boolean allocated = allocationMapper.listByCluster(clusterId).stream()
                .anyMatch(a -> a.getNamespace().equals(namespace));
        if (allocated) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "该空间已分配给租户，请通过命名空间回收流程预览并确认删除");
        }
        // 只有未分配给租户且通过可编辑检查的命名空间才能直接删除。
        k8s.delete(dto(clusterId, namespace));
        log.info("集群 {} 删除命名空间 {}", clusterId, namespace);
    }

    /**
     * 查询命名空间配额：未配置返回 null（前端「未配置」）；存在则叠加多份告警旗标（D4，平台只管理 default 那份）。
     */
    public ResourceQuotaDTO quotaGet(String clusterId, String namespace) {
        requireEditable(clusterId, namespace);
        ResourceQuotaDTO found = k8s.get(quotaDto(clusterId, namespace));
        if (found == null) {
            return null;
        }
        ResourceQuotaDTO listQuery = quotaDto(clusterId, namespace);
        List<ResourceQuotaDTO> all = k8s.list(listQuery);
        if (all != null && all.stream().filter(q -> !Boolean.TRUE.equals(q.getDedicatedGpuQuota())).count() > 1) {
            found.setMultiple(true);
        }
        return found;
    }

    /**
     * upsert 配额（对象名固定 default）：入参非 default 且非空 → 拒；空白 → 静默改写为 default。
     * get 命中则 update，否则 create（重试幂等 —— 前端错误恢复流程依赖重复提交安全）。
     */
    public ResourceQuotaDTO quotaUpsert(NamespaceQuotaUpsertRequest req) {
        requireEditable(req.getClusterId(), req.getNamespace());
        ResourceQuotaDTO quota = req.getQuota();
        forceSingleName(quota == null ? null : quota.getName());
        if (quota == null) {
            quota = new ResourceQuotaDTO();
        }
        quota.setClusterId(req.getClusterId());
        quota.setNamespace(req.getNamespace());
        quota.setName(SINGLE_NAME);
        ResourceQuotaDTO live = k8s.get(quotaDto(req.getClusterId(), req.getNamespace()));
        ResourceQuotaDTO saved = live == null ? k8s.create(quota) : k8s.update(quota);
        log.info("集群 {} 命名空间 {} {}配额", req.getClusterId(), req.getNamespace(),
                live == null ? "创建" : "更新");
        return saved;
    }

    /** 删除配额：不存在为 no-op（幂等）。 */
    public void quotaDelete(String clusterId, String namespace) {
        requireEditable(clusterId, namespace);
        ResourceQuotaDTO live = k8s.get(quotaDto(clusterId, namespace));
        if (live == null) {
            return;
        }
        // 只删除平台管理的 default 配额，保留同一空间中的其他配额。
        k8s.delete(quotaDto(clusterId, namespace));
        log.info("集群 {} 命名空间 {} 删除配额", clusterId, namespace);
    }

    /**
     * 查询命名空间限制范围：未配置返回 null；存在则叠加多份告警旗标（同 {@link #quotaGet}）。
     */
    public LimitRangeDTO limitRangeGet(String clusterId, String namespace) {
        requireEditable(clusterId, namespace);
        LimitRangeDTO found = k8s.get(limitRangeDto(clusterId, namespace));
        if (found == null) {
            return null;
        }
        // 当前展示 default 规则，另查全量列表判断是否还有其他规则同时生效。
        List<LimitRangeDTO> all = k8s.list(limitRangeDto(clusterId, namespace));
        if (all != null && all.size() > 1) {
            found.setMultiple(true);
        }
        return found;
    }

    /**
     * upsert 限制范围（对象名固定 default，同 {@link #quotaUpsert}）：先跑业务校验 {@link #validateLimitRange}
     * （类型集 + 同类型内数值序），业务规则归 platform-api，k8s-server 零逻辑。
     */
    public LimitRangeDTO limitRangeUpsert(NamespaceLimitRangeUpsertRequest req) {
        requireEditable(req.getClusterId(), req.getNamespace());
        LimitRangeDTO lr = req.getLimitRange();
        forceSingleName(lr == null ? null : lr.getName());
        if (lr == null) {
            lr = new LimitRangeDTO();
        }
        validateLimitRange(lr);
        lr.setClusterId(req.getClusterId());
        lr.setNamespace(req.getNamespace());
        lr.setName(SINGLE_NAME);
        LimitRangeDTO live = k8s.get(limitRangeDto(req.getClusterId(), req.getNamespace()));
        LimitRangeDTO saved = live == null ? k8s.create(lr) : k8s.update(lr);
        log.info("集群 {} 命名空间 {} {}限制范围", req.getClusterId(), req.getNamespace(),
                live == null ? "创建" : "更新");
        return saved;
    }

    /** 删除限制范围：不存在为 no-op（幂等）。 */
    public void limitRangeDelete(String clusterId, String namespace) {
        requireEditable(clusterId, namespace);
        LimitRangeDTO live = k8s.get(limitRangeDto(clusterId, namespace));
        if (live == null) {
            return;
        }
        // 只删除平台管理的 default 限制范围，缺少目标时已提前返回。
        k8s.delete(limitRangeDto(clusterId, namespace));
        log.info("集群 {} 命名空间 {} 删除限制范围", clusterId, namespace);
    }

    /** 按受保护命名空间规则判断该名称是否允许租户申请或回收。 */
    boolean protectedNamespace(String namespace) {
        return NamespaceProtection.protectedSpace(namespace, protection.getProtectedNamespaces());
    }

    void assertTenantNamespaceName(String namespace) {
        if (protectedNamespace(namespace)) {
            throw new IllegalArgumentException("受保护的命名空间不可申请或回收");
        }
    }

    void requireEditable(String clusterId, String namespace) {
        requireCluster(clusterId);
        NamespaceDTO ns = k8s.get(dto(clusterId, namespace));
        if (ns == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST, "命名空间不存在: " + namespace);
        }
        if (protection.isProtected(namespace)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "受保护的系统命名空间「" + namespace + "」不可修改");
        }
    }

    /** 入参名字非 default 且非空白 → 拒（10028）；空白 / null → 交由调用方静默改写为 default */
    private void forceSingleName(String incomingName) {
        if (StringUtils.hasText(incomingName) && !SINGLE_NAME.equals(incomingName)) {
            throw new CloudPlatformException(EnumResponseType.QUOTA_NAME_NOT_DEFAULT,
                    EnumResponseType.QUOTA_NAME_NOT_DEFAULT.getMsg() + "，收到: " + incomingName);
        }
    }

    /**
     * 业务校验在 platform-api（k8s-server 零逻辑）：类型集 + 同类型内数值序。
     * 任一数值项为 null = 未填 = 不约束该比较，跳过。
     */
    private void validateLimitRange(LimitRangeDTO lr) {
        List<LimitRangeItemDTO> items = lr.getLimits() == null ? List.of() : lr.getLimits();
        for (LimitRangeItemDTO it : items) {
            if (!MODELED_LIMIT_TYPES.contains(it.getType())) {
                throw new CloudPlatformException(EnumResponseType.LIMIT_RANGE_TYPE_UNSUPPORTED,
                        EnumResponseType.LIMIT_RANGE_TYPE_UNSUPPORTED.getMsg() + "，收到: " + it.getType());
            }
            // 分资源比较最大值与最小值，任一侧未配置时跳过对应约束。
            requireOrder(it.getMax(), it.getMin(), it.getType(), "cpu", ResourcePairDTO::getCpu, "max 不得小于 min");
            requireOrder(it.getMax(), it.getMin(), it.getType(), "memory", ResourcePairDTO::getMemory, "max 不得小于 min");
            // 默认请求量另与默认限制比较，CPU 和内存分别校验。
            requireOrder(it.getDefaultValue(), it.getDefaultRequest(), it.getType(), "cpu",
                    ResourcePairDTO::getCpu, "defaultRequest 不得大于 default");
            requireOrder(it.getDefaultValue(), it.getDefaultRequest(), it.getType(), "memory",
                    ResourcePairDTO::getMemory, "defaultRequest 不得大于 default");
        }
    }

    /** 同项同资源 bigger ≥ smaller；任一侧为 null → 跳过（未填 = 不约束） */
    private void requireOrder(ResourcePairDTO pairBigger, ResourcePairDTO pairSmaller, String type,
                              String resource, Function<ResourcePairDTO, BigDecimal> field, String reason) {
        if (pairBigger == null || pairSmaller == null) {
            return;
        }
        BigDecimal bigger = field.apply(pairBigger);
        BigDecimal smaller = field.apply(pairSmaller);
        if (bigger == null || smaller == null || bigger.compareTo(smaller) >= 0) {
            return;
        }
        throw new CloudPlatformException(EnumResponseType.LIMIT_RANGE_VALUE_INVALID,
                EnumResponseType.LIMIT_RANGE_VALUE_INVALID.getMsg() + "（" + type + " " + resource + " " + reason + "）");
    }

    private ResourceQuotaDTO quotaDto(String clusterId, String namespace) {
        ResourceQuotaDTO d = new ResourceQuotaDTO();
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        d.setName(SINGLE_NAME);
        return d;
    }

    private LimitRangeDTO limitRangeDto(String clusterId, String namespace) {
        LimitRangeDTO d = new LimitRangeDTO();
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        d.setName(SINGLE_NAME);
        return d;
    }

    /**
     * 分配记录及对应租户的展示名称。
     *
     * @param row 命名空间分配记录
     * @param tenantName 所属租户名称
     */
    private record AllocationInfo(PlatformTenantNamespace row, String tenantName) {}

    /** clusterId → (namespace → 租户名) 分配表叠加 */
    private Map<String, AllocationInfo> allocatedTenant(String clusterId) {
        Map<String, AllocationInfo> allocatedTenant = new HashMap<>();
        for (PlatformTenantNamespace tenantNamespace : allocationMapper.listByCluster(clusterId)) {
            PlatformTenant t = tenantMapper.selectByPrimaryKey(tenantNamespace.getTenantId());
            allocatedTenant.putIfAbsent(tenantNamespace.getNamespace(), new AllocationInfo(tenantNamespace, t != null ? t.getName() : tenantNamespace.getTenantId()));
        }
        return allocatedTenant;
    }

    /** 合并集群命名空间和平台分配信息。 */
    private NamespaceView toView(NamespaceDTO ns, Map<String, AllocationInfo> allocatedTenant) {
        NamespaceView v = new NamespaceView();
        v.setName(ns.getName());
        v.setPhase(ns.getPhase());
        v.setCreationTimestamp(ns.getCreationTimestamp());
        v.setManagedBy(isManaged(ns.getLabels()));
        v.setEditable(!protection.isProtected(ns.getName()));
        AllocationInfo allocation = allocatedTenant.get(ns.getName());
        if (allocation != null) {
            v.setAllocatedTenantName(allocation.tenantName());
            v.setAllocationId(allocation.row().getId());
            v.setAllocationLifecycle(allocation.row().getLifecycle());
            v.setAllocationExpiresAt(allocation.row().getExpiresAt());
        }
        v.setDescription(ns.getDescription());
        v.setLabels(ns.getLabels());
        v.setIpv4Pools(ns.getIpv4Pools());
        v.setIpv6Pools(ns.getIpv6Pools());
        v.setDataplaneMode(ns.getDataplaneMode());
        v.setUseWaypoint(ns.getUseWaypoint());
        return v;
    }

    private NamespaceDTO query(String clusterId) {
        NamespaceDTO q = new NamespaceDTO();
        q.setClusterId(clusterId);
        return q;
    }

    private NamespaceDTO dto(String clusterId, String name) {
        NamespaceDTO d = new NamespaceDTO();
        d.setClusterId(clusterId);
        d.setName(name);
        return d;
    }

    private void requireComponents(NamespaceUpsertRequest req, NamespaceDTO current) {
        if (ComponentFeatureGuard.opensAmbient(req.getDataplaneMode(), current == null ? null : current.getDataplaneMode(),
                req.getUseWaypoint(), current == null ? null : current.getUseWaypoint())) {
            featureGuard.require(req.getClusterId(), ComponentFeatureGuard.AMBIENT_MESH, "将命名空间纳入 ambient 网格");
        }
        if (addsPools(req, current)) {
            featureGuard.require(req.getClusterId(), "network", "为命名空间绑定 Calico 地址池");
        }
    }

    private static boolean addsPools(NamespaceUpsertRequest req, NamespaceDTO current) {
        return CalicoService.addsValues(req.getIpv4Pools(), current == null ? null : current.getIpv4Pools())
                || CalicoService.addsValues(req.getIpv6Pools(), current == null ? null : current.getIpv6Pools());
    }

    private NamespaceDTO toDto(NamespaceUpsertRequest req) {
        NamespaceDTO dto = new NamespaceDTO();
        dto.setClusterId(req.getClusterId());
        dto.setName(req.getName());
        dto.setDescription(req.getDescription());
        dto.setLabels(withoutReservedLabels(req.getLabels()));
        dto.setIpv4Pools(req.getIpv4Pools());
        dto.setIpv6Pools(req.getIpv6Pools());
        dto.setDataplaneMode(req.getDataplaneMode());
        dto.setUseWaypoint(req.getUseWaypoint());
        return dto;
    }

    /** 应用端口池维护的放行标签前缀（独立 field manager 持有，见 IngressListenerSync） */
    static final String RESERVED_INGRESS_LABEL_PREFIX = "ingress.platform.coding/";

    /**
     * 表单回传时排除命名空间归属标签和入口放行标签。放行标签由端口池独立维护，
     * 若编辑命名空间时也声明这些放行标签，端口池移除标签后仍可能保留网关访问权限。
     * 不报错：编辑表单本来就会把现有标签原样带回来，报错会让这类命名空间根本没法编辑。
     */
    static Map<String, String> withoutReservedLabels(Map<String, String> labels) {
        if (labels == null) {
            return null;
        }
        Map<String, String> out = new LinkedHashMap<>();
        labels.forEach((k, v) -> {
            if (k != null && !k.startsWith(RESERVED_INGRESS_LABEL_PREFIX) && !NamespaceOwnership.LABEL.equals(k)) {
                out.put(k, v);
            }
        });
        return out;
    }

    private boolean isManaged(Map<String, String> labels) {
        return labels != null && MANAGED_BY_VALUE.equals(labels.get(MANAGED_BY_LABEL));
    }

    private void requireCluster(String clusterId) {
        K8sCluster cluster = clusterMapper.selectByPrimaryKey(clusterId);
        if (cluster == null || cluster.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
    }
}
