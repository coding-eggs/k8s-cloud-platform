package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.models.middleware.EsIndexDetailDTO;
import com.coding.common.models.middleware.EsIndexSummaryDTO;
import com.coding.common.models.middleware.MiddlewareCatalogItemDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareFormOptionsDTO;
import com.coding.common.models.middleware.MiddlewareIndexRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareModeDTO;
import com.coding.common.models.middleware.MiddlewareOperatorInstallRequestDTO;
import com.coding.common.models.middleware.MiddlewareOperatorStatusDTO;
import com.coding.common.models.middleware.MiddlewareOperatorStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewarePasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import com.coding.common.models.page.PageResult;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperatorMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.data.models.system.PlatformMiddlewareOperation;
import com.coding.data.models.system.PlatformMiddlewareOperator;
import com.coding.platformapi.images.ImageRegistry;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.images.ImageSource;
import com.coding.platformapi.k8s.K8sMiddlewareClient;
import com.coding.platformapi.k8s.MiddlewareResultUnknownException;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.metrics.dto.MiddlewareMetricsResponse;
import com.coding.platformapi.middleware.MiddlewareBuckets;
import com.coding.platformapi.middleware.MiddlewareCatalog;
import com.coding.platformapi.middleware.MiddlewareConnections;
import com.coding.platformapi.middleware.MiddlewareProductHandler.Prepared;
import com.coding.platformapi.middleware.MiddlewareProductHandler;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import com.coding.platformapi.models.MiddlewareDeleteRequest;
import com.coding.platformapi.models.MiddlewareInstanceDetail;
import com.coding.platformapi.models.MiddlewareMetricsRequest;
import com.coding.platformapi.models.MiddlewarePasswordChangeRequest;
import com.coding.platformapi.models.MiddlewareScaleRequest;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.github.pagehelper.PageHelper;
import com.github.pagehelper.PageInfo;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

/**
 * 中间件商店的业务层：目录 + 实例台账 + 操作记录。
 *
 * <p>判定都在这边（Operator 是否就绪、形态是否支持、租户归属）；k8s-server 只负责执行与事实读取。
 *
 * <p><b>凭据</b>：密码在这里生成、随 DTO 下发、只由 k8s-server 写进 Secret；
 * 台账的 {@code spec_json} 与审计都不含密码。
 */
@Service
@Slf4j
public class MiddlewareService {

    private static final SecureRandom RANDOM = new SecureRandom();

    private final PlatformMiddlewareInstanceMapper instances;
    private final MiddlewareOwnership ownership;
    private final Map<String, MiddlewareProductHandler> productHandlers;
    private final PlatformMiddlewareOperationMapper operations;
    private final PlatformMiddlewareOperatorMapper operators;
    private final K8sMiddlewareClient client;
    private final MiddlewareCatalog catalog;
    private final JsonMapper jsonMapper;
    private final StorageClassService storageClasses;
    private final PlatformTenantNamespaceMapper allocations;
    private final RedisJsonCache cache;
    private final MetricsService metrics;
    private final ObjectStorageService objectStorage;
    private final ClusterComponentService components;
    private final ComponentFeatureGuard featureGuard;
    /** 镜像来源：把平台 Harbor 的地址填进下发给 k8s-server 的请求（CR 里改写由那边做） */
    private final ImageRegistryService imageRegistry;

    /** 引用守卫：被应用引用的实例不能删 */
    private final ApplicationReferenceGuard referenceGuard;

    /** 删实例时一并清理对外暴露（路由 / NodePort Service / 网关端口） */
    private final MiddlewareExposeService expose;

    /** 列表跨集群展示要带集群名（集群数量很小，一次查全表） */
    private final ClusterService clusters;

    /**
     * 按产品编码保存处理器映射的只读副本。创建时先核对目录和部署范围，缺少对应处理器时在准备配套资源前中止。
     *
     * @param instances 保存实例规格和归属信息
     * @param operations 跟踪中间件操作进度
     * @param operators 保存各集群的 Operator 安装记录
     * @param client 向执行面提交操作并查询实时状态
     * @param catalog 提供产品、部署模式和版本选项
     * @param jsonMapper 读写实例规格中的 JSON 数据
     * @param storageClasses 校验存储类并查询供应器
     * @param allocations 核对目标命名空间的租户分配
     * @param cache 缓存 Operator 状态和集群概览
     * @param metrics 查询实例资源用量和业务指标
     * @param objectStorage 删除实例时按数据保留选项清理配套存储桶
     * @param components 查询集群的组件能力
     * @param referenceGuard 核对应用引用，防止误删仍被使用的实例
     * @param imageRegistry 校验并解析平台镜像仓库
     * @param expose 清理实例对外暴露的端点
     * @param clusters 提供集群标识与显示名称的对应关系
     * @param ownership 解析和校验实例归属
     * @param featureGuard 校验开启指标采集所需的组件能力
     * @param productHandlers 以产品编码为键的创建、连接及规格处理器
     */
    public MiddlewareService(PlatformMiddlewareInstanceMapper instances,
                             PlatformMiddlewareOperationMapper operations,
                             PlatformMiddlewareOperatorMapper operators,
                             K8sMiddlewareClient client,
                             MiddlewareCatalog catalog,
                             JsonMapper jsonMapper,
                             StorageClassService storageClasses,
                             PlatformTenantNamespaceMapper allocations,
                             RedisJsonCache cache,
                             MetricsService metrics,
                             ObjectStorageService objectStorage,
                             ClusterComponentService components,
                             ApplicationReferenceGuard referenceGuard,
                             ImageRegistryService imageRegistry,
                             MiddlewareExposeService expose,
                             ClusterService clusters, MiddlewareOwnership ownership, ComponentFeatureGuard featureGuard,
                             Map<String, MiddlewareProductHandler> productHandlers) {
        this.productHandlers = Map.copyOf(productHandlers);
        this.featureGuard = featureGuard;
        this.ownership = ownership;
        this.expose = expose;
        this.instances = instances;
        this.operations = operations;
        this.operators = operators;
        this.client = client;
        this.catalog = catalog;
        this.jsonMapper = jsonMapper;
        this.storageClasses = storageClasses;
        this.allocations = allocations;
        this.cache = cache;
        this.metrics = metrics;
        this.objectStorage = objectStorage;
        this.components = components;
        this.referenceGuard = referenceGuard;
        this.imageRegistry = imageRegistry;
        this.clusters = clusters;
    }

    // ==================== 目录 ====================

    /**
     * 商店清单（含本集群 Operator 状态与实例数）。
     *
     * @param clusterId 目标集群标识
     * @param tenantId 租户标识
     */
    public List<MiddlewareCatalogItemDTO> catalog(String clusterId, String tenantId) {
        return catalog(clusterId, tenantId, false);
    }

    /**
     * 商店清单（含本集群 Operator 状态与实例数）。
     *
     * @param clusterId 目标集群标识
     * @param tenantId 租户标识
     * @param includeResources 是否为依赖 Operator 的产品附带 Operator 资源信息
     */
    public List<MiddlewareCatalogItemDTO> catalog(String clusterId, String tenantId, boolean includeResources) {
        requireCluster(clusterId);
        // Operator 状态要逐个 Operator 查 helm release + CRD + 工作负载，列表/商店卡片都会打到它：
        // 用 Redis 缓存一个短 TTL（安装完成后最多旧 30s，比每次进页面查 6 遍值）
        List<MiddlewareOperatorStatusDTO> stats = cache.get(
                "middleware:operator-status:" + clusterId, Duration.ofSeconds(30),
                new TypeReference<List<MiddlewareOperatorStatusDTO>>() {
                },
                () -> client.operatorStatus(statusRequest(clusterId)));
        List<PlatformMiddlewareInstance> all = visibleInstances(clusterId, null, tenantId);

        return catalog.items().stream().map(item -> {
            MiddlewareCatalogItemDTO dto = new MiddlewareCatalogItemDTO();
            dto.setCode(item.code());
            dto.setName(item.name());
            dto.setDescription(item.description());
            dto.setChartBacked(catalog.chartBacked(item.code()));
            dto.setModes(item.modes().stream()
                    .map(m -> new MiddlewareModeDTO(m.mode(), m.label(), m.minReplicas(),
                            m.fixedReplicas(), m.replicasLabel(), m.help()))
                    .toList());
            dto.setVersions(item.versions());
            stats.stream().filter(s -> item.code().equals(s.getCode())).findFirst().ifPresent(s -> {
                if (includeResources && !dto.isChartBacked()) {
                    dto.setOperatorResources(s.getOperatorResources());
                }
                dto.setOperatorInstalled(s.isInstalled());
                dto.setOperatorReady(s.isReady());
                dto.setOperatorAvailable(s.isAvailable());
                dto.setChartVersion(s.getChartVersion());
                dto.setInstalledChartVersion(s.getInstalledChartVersion());
                dto.setUpgradeAvailable(s.isUpgradeAvailable());
                dto.setOperatorMessage(s.getMessage());
            });
            dto.setInstanceCount((int) all.stream()
                    .filter(i -> item.code().equals(i.getCode()))
                    .filter(i -> tenantId == null || tenantId.equals(i.getTenantId()))
                    .count());
            return dto;
        }).toList();
    }

    /**
     * 创建表单的可选项：命名空间按租户分配表收窄，存储类只取名称，不能调用平台专属的完整列表接口。
     * 读失败降级为空列表，不让一个存储类查询把整个表单打挂。
     */
    public MiddlewareFormOptionsDTO formOptions(String clusterId, String tenantId) {
        requireCluster(clusterId);
        MiddlewareFormOptionsDTO out = new MiddlewareFormOptionsDTO();
        List<PlatformTenantNamespace> spaces = tenantId == null ? allocations.listActiveByCluster(clusterId)
                : allocations.listByTenantAndCluster(tenantId, clusterId);
        out.setNamespaces(spaces.stream()
                .filter(a -> tenantId == null || tenantId.equals(a.getTenantId()))
                .map(PlatformTenantNamespace::getNamespace)
                .filter(Objects::nonNull)
                .distinct().sorted().toList());
        Map<String, String> issues = new LinkedHashMap<>();
        Map<String, String> warnings = new LinkedHashMap<>();
        try {
            List<StorageClassProvisionerDTO> provisioners = storageClasses.provisioners(clusterId);
            out.setStorageClasses(provisioners.stream()
                    .map(StorageClassProvisionerDTO::getName)
                    .filter(Objects::nonNull)
                    .sorted().toList());
            for (StorageClassProvisionerDTO sc : provisioners) {
                // 对同一条记录优先展示不可用原因，默认类还要提供未指定名称时的提示。
                collectStorageHint(sc, issues, warnings);
            }
        } catch (RuntimeException e) {
            out.setStorageClasses(List.of());
            issues.put("", "无法读取存储类，请刷新后重试");
        }
        out.setStorageClassIssues(issues);
        out.setStorageClassWarnings(warnings);
        try {
            ComponentFlagDTO objectStorage = components.flags(clusterId).get(ComponentFeatureGuard.OBJECT_STORAGE);
            out.setObjectStorageIssue(ComponentFeatureGuard.unavailableReason(objectStorage));
            if (out.getObjectStorageIssue() == null) {
                out.setObjectStorageWarning(objectStorage.warning());
            }
        } catch (RuntimeException e) {
            out.setObjectStorageIssue("无法读取对象存储状态，请重新探测");
        }
        out.setObjectStorageAvailable(out.getObjectStorageIssue() == null);
        HarborInstallLocator.Gate imageGate = imageRegistry.platformGate(clusterId);
        out.setPlatformImageIssue(imageGate.issue());
        out.setPlatformImageWarning(imageGate.warning());
        return out;
    }

    /** 不可用原因优先于一般警告，保留按名称和默认选择两种查找方式。 */
    private static void collectStorageHint(StorageClassProvisionerDTO sc, Map<String, String> issues,
                                           Map<String, String> warnings) {
        if (sc.getName() == null) {
            return;
        }
        if (!isBlank(sc.getUnavailableReason())) {
            issues.put(sc.getName(), sc.getUnavailableReason());
            if (Boolean.TRUE.equals(sc.getIsDefault())) {
                issues.put("", "默认存储类 " + sc.getName() + " 不可用，" + sc.getUnavailableReason());
            }
            return;
        }
        if (isBlank(sc.getWarning())) {
            return;
        }
        warnings.put(sc.getName(), sc.getWarning());
        if (Boolean.TRUE.equals(sc.getIsDefault())) {
            warnings.put("", sc.getWarning());
        }
    }

    /**
     * 安装/升级 Operator（管理员）。
     *
     * @param clusterId 目标集群标识
     * @param code 要安装或升级 Operator 的中间件产品编码
     */
    public MiddlewareOperatorStatusDTO installOperator(String clusterId, String code) {
        catalog.require(code);
        MiddlewareOperatorInstallRequestDTO req = new MiddlewareOperatorInstallRequestDTO();
        req.setClusterId(clusterId);
        req.setCode(code);
        ImageRegistry registry = imageRegistry.resolve(clusterId);
        if (registry.enabled()) {
            req.setImageRegistryHost(registry.host());
            req.setImageRegistryProject(registry.project());
        }
        MiddlewareOperatorStatusDTO status = client.operatorInstall(req);
        persistOperator(clusterId, status);
        return status;
    }

    /**
     * 查询中间件 Operator 信息。
     *
     * @param clusterId 目标集群标识
     */
    public List<PlatformMiddlewareOperator> operators(String clusterId) {
        return operators.selectByCluster(clusterId);
    }

    // ==================== 实例 ====================

    /** 租户只查询有效分配中的实例，平台管理视图可核对所有未删除实例。 */
    private List<PlatformMiddlewareInstance> visibleInstances(String clusterId, String code, String tenantId) {
        if (tenantId == null) {
            return isBlank(clusterId) ? instances.selectAll(code) : instances.selectByCluster(clusterId, code);
        }
        return instances.selectByTenant(tenantId, code).stream()
                .filter(i -> tenantId.equals(i.getTenantId()) && (isBlank(clusterId) || clusterId.equals(i.getClusterId())))
                .toList();
    }

    /**
     * 实例列表（租户按归属收窄）。
     *
     * @param clusterId 目标集群标识
     * @param code 按中间件产品编码筛选，传 {@code null} 时不限产品
     * @param tenantId 租户标识
     * @param namespace 资源所属的命名空间
     */
    public List<PlatformMiddlewareInstance> list(String clusterId, String code, String tenantId, String namespace) {
        List<PlatformMiddlewareInstance> rows = visibleInstances(clusterId, code, tenantId).stream()
                .filter(i -> isBlank(namespace) || namespace.equals(i.getNamespace()))
                .toList();
        rows.stream()
                .collect(Collectors.groupingBy(
                        r -> r.getClusterId() + "|" + r.getCode() + "|" + r.getNamespace(),
                        LinkedHashMap::new,
                        Collectors.toList()))
                .values()
                .forEach(this::refreshGroup);
        fillAppNames(rows);
        fillClusterNames(rows);
        return rows;
    }

    /** 集群名（非列）：集群已删除 → null，前端退回 clusterId，不伪造 */
    private void fillClusterNames(List<PlatformMiddlewareInstance> rows) {
        if (rows.isEmpty()) {
            return;
        }
        Map<String, String> names = new HashMap<>();
        for (ClusterService.ClusterOption c : clusters.options()) {
            names.put(c.clusterId(), c.clusterName());
        }
        rows.forEach(r -> r.setClusterName(names.get(r.getClusterId())));
    }

    /**
     * 总览用：一个实例的「所在 ns + 租户 + 实时状态」（状态口径同 {@link #list}）。
     *
     * @param namespace 命名空间名称
     * @param tenantId 租户标识
     * @param status 实时查询到的状态
     */
    public record LiveStatus(String namespace, String tenantId, String status) {
    }

    /** 实时状态读失败的实例在总览里的状态值（{@code OverviewBuckets.middleware} 见到它即整块「—」） */
    public static final String UNKNOWN_STATUS = "UNKNOWN";

    /**
     * 某集群全部中间件实例的实时状态（总览计数用）。整集群一份，Redis 缓存 45s，
     * 与聚合快照同 TTL —— 总览刷新不会每次打 N 组 status 往返。过滤（租户 / ns）由调用方在结果上做。
     */
    public List<LiveStatus> liveStatuses(String clusterId) {
        return cache.get("overview:mw:" + clusterId, Duration.ofSeconds(45),
                new TypeReference<List<LiveStatus>>() {
                },
                () -> {
                    List<LiveStatus> out = new ArrayList<>();
                    instances.selectByCluster(clusterId, null).stream()
                            .collect(Collectors.groupingBy(
                                    r -> r.getCode() + "|" + r.getNamespace(),
                                    LinkedHashMap::new,
                                    Collectors.toList()))
                            .values()
                            .forEach(group -> {
                                // 读不到实时状态 → UNKNOWN（台账值是「提交时」快照，不能当成现在正常）
                                boolean live = refreshGroup(group);
                                group.forEach(r -> out.add(new LiveStatus(r.getNamespace(), r.getTenantId(),
                                        live ? r.getStatus() : UNKNOWN_STATUS)));
                            });
                    return out;
                });
    }

    /**
     * 一次批量读同一 (code, namespace) 下所有实例的状态，失败静默保留台账值。
     * @return 是否读到了（列表页忽略返回值；总览据此把读失败的实例标 {@code UNKNOWN}，不按台账值计数）
     */
    private boolean refreshGroup(List<PlatformMiddlewareInstance> group) {
        PlatformMiddlewareInstance first = group.get(0);
        try {
            MiddlewareStatusRequestDTO req = new MiddlewareStatusRequestDTO();
            req.setClusterId(first.getClusterId());
            req.setCode(first.getCode());
            req.setNamespace(first.getNamespace());
            req.setNames(group.stream().map(PlatformMiddlewareInstance::getName).toList());
            // 名字→id：k8s-server 侧用实例标签找 Pod（Redis 哨兵的数据/哨兵 Pod 标签不同）
            req.setInstanceIds(group.stream().collect(Collectors.toMap(
                    PlatformMiddlewareInstance::getName, PlatformMiddlewareInstance::getId, (a, b) -> a)));
            req.setTenantId(first.getTenantId());
            List<MiddlewareStatusResultDTO> result = client.status(first.getCode(), req);
            // 空响应仍视为调用成功，保留原状态。只有捕获到运行时异常才返回 false。
            if (result == null || result.isEmpty()) {
                return true;
            }
            Map<String, MiddlewareStatusResultDTO> byName = result.stream().collect(Collectors.toMap(
                    MiddlewareStatusResultDTO::getName, r -> r,
                    (a, b) -> a));
            // 重复响应按首条合并，未返回的实例沿用台账。
            for (PlatformMiddlewareInstance row : group) {
                applyLiveStatus(row, byName.get(row.getName()));
            }
            return true;
        } catch (RuntimeException ignored) {
            // 读状态失败不影响列表
            return false;
        }
    }

    /** 删除中的本地状态和用户选定的版本优先，实时消息仍按本次查询更新。 */
    private static void applyLiveStatus(PlatformMiddlewareInstance row, MiddlewareStatusResultDTO live) {
        if (live == null) {
            return;
        }
        row.setStatus(mapK8sStatus(row.getStatus(), live.getStatus()));
        row.setMessage(live.getMessage());
        // Redis、MySQL、PostgreSQL、RabbitMQ 和 Nacos 等实例可能没有保存版本。
        if (isBlank(row.getVersion()) && !isBlank(live.getVersion())) {
            row.setVersion(live.getVersion());
        }
    }

    private static String mapK8sStatus(String current, String k8s) {
        // 删除中的实例保留本地状态，避免被集群返回的运行状态覆盖。
        if ("DELETING".equals(current)) {
            return current;
        }
        return switch (k8s == null ? "" : k8s) {
            case "READY" -> "READY";
            case "DEGRADED" -> "DEGRADED";
            case "FAILED" -> "FAILED";
            default -> "CREATING";
        };
    }

    /**
     * 实例详情。
     *
     * @param instanceId 在当前访问范围内查找的中间件实例标识
     * @param tenantId 租户标识
     */
    public PlatformMiddlewareInstance get(String instanceId, String tenantId) {
        PlatformMiddlewareInstance app = tenantId == null ? instances.selectByPrimaryKey(instanceId)
                : instances.selectAccessibleById(instanceId, tenantId);
        if (app == null || app.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        assertOwned(app, tenantId);
        return app;
    }

    /**
     * 校验产品及租户范围，保存实例和操作后下发。集群请求返回后记录操作结果，实例就绪状态另行探测。
     *
     * @param req 创建表单，未选择版本时回填目录中的首个可选版本
     * @param operator 创建人
     * @param tenantId 当前租户，平台视图为空时按命名空间确定归属
     * @return 创建操作的标识
     * @throws CloudPlatformException 无权使用命名空间、规格不可用或集群拒绝创建
     */
    public Long create(MiddlewareCreateRequest req, String operator, String tenantId) {
        // 先核对租户范围、模式和版本，沿用直接创建与应用依赖创建共用的校验顺序。
        CreationTarget target = validateTarget(req, tenantId);
        // 编码已通过目录校验，缺少对应的处理器属于装配错误，不能继续创建配套资源。
        MiddlewareProductHandler product = productHandlers.get(req.getCode());
        if (product == null) {
            throw new IllegalStateException("未注册中间件产品处理器：" + req.getCode());
        }
        // 产品先确认部署位置，例如使用固定 Service 名称的 Chart 不能在同一命名空间重复安装。
        product.validatePlacement(req);
        // 配套资源创建前先确认 Operator、镜像源、监控与存储可用。
        validateResources(req, target.item(), product);
        // 产品的规格校验必须在建桶等外部写入之前完成。
        product.validateCreate(req);

        String name = "mw-" + req.getCode() + "-" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        // 先组装实例，避免本地参数处理失败时已经建桶。
        PlatformMiddlewareInstance instance = newInstance(req, operator, name, target);
        // 产品在返回前负责回收本次准备失败的资源，返回后由创建流程负责。
        Prepared prepared = product.prepareCreate(req, operator, target.tenantId(), name);
        PlatformMiddlewareOperation op = null;
        boolean inserted = false;
        boolean k8sCalled = false;
        try {
            // 先生成不含凭据的配置快照。只有插入成功后，失败路径才会更新该实例。
            instance.setSpecJson(toSpecJson(req, prepared));
            if (instances.insert(instance) != 1) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "未能保存中间件实例记录，未下发创建");
            }
            inserted = true;
            // 记录操作成功后才允许下发，避免没有操作记录的集群写入。
            op = newOperation(instance, "CREATE", operator);
            // 公共字段和产品凭据分别组装，生成的密码只进入下发请求。
            MiddlewareCreateRequestDTO dto = createRequest(req, instance);
            // 追加此次授权的产品字段，存储密钥只随创建请求下发。
            prepared.configureCreate(dto);
            // 为本次创建请求生成初始口令，实例规格台账不写入这个值。
            dto.setPassword(randomPassword());
            dto.setTenantId(target.tenantId());
            // 选用平台镜像源时按当前集群的镜像仓库改写。
            applyImageRegistry(dto, instance.getClusterId(), req.getImageSource());
            // 下发后仅明确的业务拒绝可判为创建失败，回执缺失时保留实例供核对。
            k8sCalled = true;
            // 显式检查执行面回执，缺少确认时不能按创建成功处理。
            requireAcknowledged(client.create(req.getCode(), dto));
        } catch (RuntimeException failure) {
            // 先回收可确认尚未使用的资源，记账异常不能阻止这一步。
            prepared.onFailure(k8sCalled);
            boolean uncertain = k8sCalled && (failure instanceof MiddlewareResultUnknownException
                    || !(failure instanceof CloudPlatformException));
            if (inserted && !uncertain) {
                markCreateFailed(instance, failure);
            }
            if (op != null) {
                // 下发结果不明确时记录待核对状态，明确失败时只写入可展示的业务提示。
                finish(op, uncertain ? UNKNOWN_STATUS : "FAILED",
                        uncertain ? "创建结果未确认，请先核对实例状态"
                                : FailureDiagnostics.businessMessage(failure, "中间件实例创建失败"));
            }
            throw failure;
        }
        // 集群已经确认创建。成功记录保存异常不得触发创建补偿、软删除或失败记账。
        confirmCreation(op);
        return op.getId();
    }

    /** 只重试成功记账。若写入响应丢失，条件更新返回零行时还需核对实际终态。 */
    private void confirmCreation(PlatformMiddlewareOperation op) {
        op.setStatus("SUCCESS");
        op.setFinishedAt(new Date());
        boolean saved = false;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                saved = operations.updateById(op) == 1;
                break;
            } catch (RuntimeException failure) {
                log.warn("中间件创建操作 {} 第 {} 次保存结果失败，异常类型 {}",
                        op.getId(), attempt, failure.getClass().getSimpleName());
            }
        }
        if (saved) {
            return;
        }
        try {
            PlatformMiddlewareOperation current = operations.selectByPrimaryKey(op.getId());
            if (current != null && "SUCCESS".equals(current.getStatus())) {
                return;
            }
        } catch (RuntimeException failure) {
            log.error("中间件创建操作 {} 无法核对记账结果，异常类型 {}", op.getId(), failure.getClass().getSimpleName());
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "集群已确认创建，操作记录未确认，请核对实例状态，勿重复创建");
    }

    /**
     * 创建校验后使用的产品定义与实例归属。
     *
     * @param item 已核对模式和版本的产品目录项
     * @param tenantId 按当前视图及命名空间确定的归属租户
     */
    private record CreationTarget(MiddlewareCatalog.Item item, String tenantId) {
    }

    /** 租户先检查有效分配，平台视图沿用命名空间归属查询，最后校验产品版本。 */
    private CreationTarget validateTarget(MiddlewareCreateRequest req, String tenantId) {
        if (tenantId != null
                && allocations.selectByTenantClusterNs(tenantId, req.getClusterId(), req.getNamespace()) == null) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, "该命名空间未分配、已到期或正在回收");
        }
        MiddlewareCatalog.Item item = catalog.require(req.getCode());
        MiddlewareCatalog.Mode mode = catalog.requireMode(item, req.getMode());
        if (req.getReplicas() != null && req.getReplicas() < mode.minReplicas()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    item.name() + " 的「" + mode.label() + "」至少需要 " + mode.minReplicas() + " 个节点");
        }
        if (isBlank(req.getClusterId()) || isBlank(req.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择集群与命名空间");
        }
        // 平台视图按实际的命名空间分配关系确定实例归属。
        if (tenantId == null) {
            tenantId = ownership.owner(req.getClusterId(), req.getNamespace());
        }
        // 未指定版本时选择目录首项，显式版本仍须在产品清单内。
        if (!item.versions().isEmpty()) {
            String version = isBlank(req.getVersion()) ? item.versions().get(0) : req.getVersion().trim();
            if (!catalog.supportsVersion(item, version)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        item.name() + " 不支持版本 " + version + "，可选：" + String.join(" / ", item.versions()));
            }
            req.setVersion(version);
        }
        return new CreationTarget(item, tenantId);
    }

    /** 仅需 Operator 可以处理新实例。直接使用 Helm 的产品跳过 Operator 检查。 */
    private void validateResources(MiddlewareCreateRequest req, MiddlewareCatalog.Item item,
                                   MiddlewareProductHandler product) {
        if (!catalog.chartBacked(req.getCode())) {
            // 允许部分副本就绪但已能受理新实例的 Operator。
            requireOperatorReady(req.getClusterId(), req.getCode(), item.name());
        }
        // 必须在创建平台桶、实例台账和操作记录前完成可选功能校验。
        if ("PLATFORM".equalsIgnoreCase(req.getImageSource())) {
            imageRegistry.requirePlatform(req.getClusterId());
        }
        if (Boolean.TRUE.equals(req.getMetricsEnabled())) {
            featureGuard.require(req.getClusterId(), ComponentFeatureGuard.SERVICE_MONITOR, "开启中间件业务指标采集");
        }
        // 按产品判断未指定容量时是否还要创建持久卷。
        if (product.requiresStorage(req)) {
            storageClasses.requireAvailable(req.getClusterId(), req.getStorageClass(), "创建中间件存储卷");
        }
    }

    /** 仅构造本次创建的实例，插入时机和失败处理留在创建入口。 */
    private static PlatformMiddlewareInstance newInstance(MiddlewareCreateRequest req, String operator,
                                                         String name, CreationTarget target) {
        MiddlewareCatalog.Item item = target.item();
        PlatformMiddlewareInstance instance = new PlatformMiddlewareInstance();
        instance.setId("mwi_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
        instance.setClusterId(req.getClusterId());
        instance.setNamespace(req.getNamespace());
        instance.setCode(req.getCode());
        instance.setMode(req.getMode());
        instance.setName(name);
        // 未填显示名时保留产品名和随机名称最后四位。
        instance.setDisplayName(isBlank(req.getDisplayName())
                ? item.name() + "-" + name.substring(name.length() - 4) : req.getDisplayName());
        instance.setVersion(req.getVersion() == null ? "" : req.getVersion());
        instance.setStatus("CREATING");
        instance.setTenantId(target.tenantId());
        instance.setAppId(req.getAppId());
        instance.setAppNodeId(req.getAppNodeId());
        instance.setCreatedBy(operator);
        instance.setCreatedAt(new Date());
        instance.setUpdatedAt(new Date());
        return instance;
    }

    /** 实例身份使用台账值。规格和开关按原接口的空值规则传给执行面。 */
    private static MiddlewareCreateRequestDTO createRequest(MiddlewareCreateRequest req,
                                                            PlatformMiddlewareInstance instance) {
        MiddlewareCreateRequestDTO dto = new MiddlewareCreateRequestDTO();
        dto.setInstanceId(instance.getId());
        dto.setClusterId(instance.getClusterId());
        dto.setCode(instance.getCode());
        dto.setMode(instance.getMode());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setDisplayName(instance.getDisplayName());
        dto.setVersion(instance.getVersion());
        dto.setReplicas(req.getReplicas());
        dto.setReplicasPerShard(req.getReplicasPerShard());
        dto.setCpuRequest(req.getCpuRequest());
        dto.setCpuLimit(req.getCpuLimit());
        dto.setMemoryRequest(req.getMemoryRequest());
        dto.setMemoryLimit(req.getMemoryLimit());
        dto.setStorageSize(req.getStorageSize());
        dto.setStorageClass(req.getStorageClass());
        dto.setKibana(Boolean.TRUE.equals(req.getKibana()));
        dto.setTls(!Boolean.FALSE.equals(req.getTls()));   // 缺省开
        dto.setIk(Boolean.TRUE.equals(req.getIk()));
        dto.setMetricsEnabled(Boolean.TRUE.equals(req.getMetricsEnabled()));
        dto.setEtcdReplicas(req.getEtcdReplicas());
        dto.setLocalStorageSize(req.getLocalStorageSize());
        dto.setAuthEnabled(Boolean.TRUE.equals(req.getAuthEnabled()));
        return dto;
    }

    /** 空响应或否定回执都不足以授权后续的清理和成功记账。 */
    private static void requireAcknowledged(Boolean accepted) {
        if (!Boolean.TRUE.equals(accepted)) {
            throw new MiddlewareResultUnknownException();
        }
    }

    /** 明确创建失败时将已插入的台账标记失败并软删除。 */
    private void markCreateFailed(PlatformMiddlewareInstance instance, RuntimeException failure) {
        instance.setStatus("FAILED");
        instance.setMessage(FailureDiagnostics.businessMessage(failure, "中间件实例创建失败"));
        instance.setUpdatedAt(new Date());
        instance.setDeletedAt(new Date());
        instances.updateById(instance);
    }

    /**
     * 查询连接页信息和应用依赖默认连接。
     *
     * @param instanceId 实例标识
     * @param tenantId 当前租户，平台视图可为空
     * @return 连接地址、凭据引用和应用需要的结构化连接信息
     * @throws CloudPlatformException 实例不存在或无权访问
     */
    public MiddlewareConnectionDTO connection(String instanceId, String tenantId) {
        // 先校验台账归属，应用依赖和连接页再从同一产品定义获取地址。
        PlatformMiddlewareInstance instance = requireInstance(instanceId, tenantId);
        // 找不到对应产品时只返回页面提示，不向应用依赖提供其他产品的连接。
        MiddlewareProductHandler product = productHandlers.get(Objects.requireNonNull(instance.getCode()));
        if (product == null) {
            return MiddlewareConnections.view(instance, List.of(), List.of(), "该中间件暂未提供连接方式说明。", null);
        }
        return product.connection(instance);
    }

    /**
     * 详情页的聚合：台账 + 规格 + 连接方式 + 集群里的实时对象。
     * 集群读失败不整体失败 —— 台账和连接方式仍然有值，实时部分留空并带原因。
     */
    public MiddlewareInstanceDetail detail(String instanceId, String tenantId) {
        // 先确认调用者能访问目标实例，后续用台账中的位置查询实际状态。
        PlatformMiddlewareInstance instance = requireInstance(instanceId, tenantId);
        // 创建时保存的状态不足以反映当前就绪情况，详情和列表都按集群实时结果刷新。
        refreshGroup(List.of(instance));
        // 关联应用名称供详情展示，实例是否就绪仍以实时查询结果为准。
        fillAppNames(List.of(instance));
        MiddlewareInstanceDetail out = new MiddlewareInstanceDetail();
        out.setInstance(instance);
        out.setSpec(parseSpec(instance.getSpecJson()));
        // 复用连接查询入口，按实例归属和产品定义生成连接说明。
        out.setConnection(connection(instanceId, tenantId));
        try {
            MiddlewareDetailRequestDTO req = new MiddlewareDetailRequestDTO();
            req.setClusterId(instance.getClusterId());
            req.setCode(instance.getCode());
            req.setNamespace(instance.getNamespace());
            req.setName(instance.getName());
            req.setInstanceId(instance.getId());
            req.setTenantId(instance.getTenantId());
            out.setLive(client.detail(instance.getCode(), req));
        } catch (RuntimeException e) {
            log.warn("中间件实例实时状态读取失败", FailureDiagnostics.diagnostic(e));
            out.setLiveError(FailureDiagnostics.businessMessage(e, "读取中间件实时状态失败，请检查集群连接"));
        }
        return out;
    }

    /**
     * 实例的操作记录（新到旧）。page/size 都给了才走 PageHelper 分页，否则全量；
     * {@code startPage} 必须紧贴 {@code selectByInstance}（前面的归属校验也是查询，会把分页吃掉）。
     */
    public PageResult<PlatformMiddlewareOperation> operations(String instanceId, String tenantId,
                                                             Integer page, Integer size) {
        requireInstance(instanceId, tenantId);
        boolean paged = page != null && size != null;
        if (paged) {
            PageHelper.startPage(page, size);
        }
        List<PlatformMiddlewareOperation> rows = operations.selectByInstance(instanceId);
        long total = paged ? new PageInfo<>(rows).getTotal() : rows.size();
        return PageResult.of(rows, total);
    }

    /**
     * 实例的**索引列表**（Elasticsearch）。
     *
     * <p>台账给身份与坐标（集群/命名空间/CR 名），索引本身由 k8s-server 到 ES 里现查 ——
     * 它不是 K8s 对象，集群里没有对应的资源可以列。
     */
    public List<EsIndexSummaryDTO> indices(String instanceId, String tenantId) {
        PlatformMiddlewareInstance instance = requireIndexableInstance(instanceId, tenantId);
        // 从已校验的实例构造查询目标，交给对应产品返回索引列表。
        return client.indices(instance.getCode(), indexRequest(instance));
    }

    /** 单个索引的 mapping / settings / aliases（aliases 里带各自的 filter）。 */
    public EsIndexDetailDTO index(String instanceId, String index, String tenantId) {
        PlatformMiddlewareInstance instance = requireIndexableInstance(instanceId, tenantId);
        if (index == null || index.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少索引名");
        }
        MiddlewareIndexRequestDTO req = indexRequest(instance);
        req.setIndex(index);
        return client.index(instance.getCode(), req);
    }

    /** 删除一个索引（数据一并删除，不可恢复）。名字是否为单个具体索引由 k8s-server 把关。 */
    public void deleteIndex(String instanceId, String index, String tenantId) {
        PlatformMiddlewareInstance instance = requireIndexableInstance(instanceId, tenantId);
        if (index == null || index.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少索引名");
        }
        MiddlewareIndexRequestDTO req = indexRequest(instance);
        req.setIndex(index);
        client.deleteIndex(instance.getCode(), req);
    }

    /** 台账定位 + 能力判断：只有 ES 有索引这个概念，其余直接拒，不白跑一次集群调用。 */
    private PlatformMiddlewareInstance requireIndexableInstance(String instanceId, String tenantId) {
        PlatformMiddlewareInstance instance = requireInstance(instanceId, tenantId);
        if (!"elasticsearch".equals(instance.getCode())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "只有 Elasticsearch 实例支持索引查询");
        }
        return instance;
    }

    private static MiddlewareIndexRequestDTO indexRequest(PlatformMiddlewareInstance instance) {
        MiddlewareIndexRequestDTO req = new MiddlewareIndexRequestDTO();
        req.setClusterId(instance.getClusterId());
        req.setCode(instance.getCode());
        req.setNamespace(instance.getNamespace());
        req.setName(instance.getName());
        req.setInstanceId(instance.getId());
        req.setTenantId(instance.getTenantId());
        return req;
    }

    /**
     * 实例的监控曲线（CPU / 内存 / 网络 / 磁盘），一次返回四张图。
     *
     * <p>Pod 集合与状态判定同口径 —— 由 k8s-server 按适配器 selector 读出来，再拼成 pod 名正则交给 Prometheus。
     * 不按工作负载名猜：一个实例可能有多个工作负载（ES+Kibana、Redis 哨兵两个 CR、Kafka 的 StrimziPodSet）。
     */
    public MiddlewareMetricsResponse metrics(MiddlewareMetricsRequest req) {
        PlatformMiddlewareInstance instance = requireInstance(req.getInstanceId(), req.getTenantId());
        long end = req.getEnd() == null ? System.currentTimeMillis() / 1000 : req.getEnd();
        long start = req.getStart() == null || req.getStart() >= end ? end - 1800 : req.getStart();
        List<String> pods = podNamesOf(instance);
        if (pods.isEmpty()) {
            return MiddlewareMetricsResponse.empty();
        }
        String regex = "^(?:" + pods.stream().map(MiddlewareService::escapeRegex)
                .collect(Collectors.joining("|")) + ")$";
        MiddlewareMetricsResponse base =
                metrics.middlewareInstance(instance.getClusterId(), instance.getNamespace(), regex, start, end);
        // 业务指标默认不采：只有创建时打开了开关（spec_json.metricsEnabled）才去查
        if (!Boolean.TRUE.equals(parseSpec(instance.getSpecJson()).get("metricsEnabled"))) {
            return base.withBusiness(List.of());
        }
        // 业务指标：清单在 MiddlewareCatalog 里按 code 声明；没有声明就只回四张资源图
        List<MiddlewareMetricsResponse.BusinessMetric> business =
                catalog.require(instance.getCode()).metrics().stream()
                        .map(def -> new MiddlewareMetricsResponse.BusinessMetric(
                                def.key(), def.label(),
                                metrics.businessMetric(instance.getClusterId(), instance.getNamespace(), regex,
                                        def.query(), def.unit(), start, end),
                                def.kind().name(), def.goodWhenNonZero(), def.goodLabel(), def.badLabel()))
                        .toList();
        return base.withBusiness(business);
    }

    /** 该实例当前在集群里的 Pod 名（读不到就当没有，图表显示「无数据」）。 */
    private List<String> podNamesOf(PlatformMiddlewareInstance instance) {
        try {
            return podNames(instance, false);
        } catch (RuntimeException e) {
            return List.of();
        }
    }

    /** 监控聚合调用方需要区分「查询失败」与「尚无 Pod」。 */
    List<String> podNames(PlatformMiddlewareInstance instance, boolean monitoring) {
        MiddlewareDetailRequestDTO req = new MiddlewareDetailRequestDTO();
        req.setClusterId(instance.getClusterId());
        req.setCode(instance.getCode());
        req.setNamespace(instance.getNamespace());
        req.setName(instance.getName());
        req.setInstanceId(instance.getId());
        req.setTenantId(instance.getTenantId());
        MiddlewareInstanceLiveDTO live = monitoring ? client.monitorDetail(instance.getCode(), req) : client.detail(instance.getCode(), req);
        if (live == null || live.getPods() == null) {
            return List.of();
        }
        return live.getPods().stream().map(MiddlewareInstanceLiveDTO.PodView::getName)
                .filter(Objects::nonNull).toList();
    }

    /** Prometheus 是 RE2：没有 {@code \Q..\E}，这里手工转义元字符（Pod 名本是 DNS label）。 */
    private static String escapeRegex(String s) {
        return s.replaceAll("([\\\\.^$*+?()\\[\\]{}|])", "\\\\$1");
    }

    /**
     * 改实例的 root 口令（目前只有 Milvus，且实例必须已开启鉴权）。
     *
     * <p>新口令留空 = 平台生成（与创建同一套随机口令）；**不回显**，用户去 Secret
     * {@code <实例名>-milvus-auth} 的 {@code password} 键取。旧口令由 k8s-server 从 Secret 读，
     * 平台全程不接触。
     */
    public void changePassword(MiddlewarePasswordChangeRequest req, String tenantId) {
        PlatformMiddlewareInstance instance = requireInstance(req.getInstanceId(), tenantId);
        if (!"milvus".equals(instance.getCode())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该中间件不支持改密码");
        }
        if (!Boolean.TRUE.equals(parseSpec(instance.getSpecJson()).get("authEnabled"))) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "实例没有开启鉴权，没有口令可改（要鉴权请按「开启鉴权」重建）");
        }
        String password = isBlank(req.getNewPassword()) ? randomPassword() : req.getNewPassword().trim();
        if (password.length() < 8 || password.length() > 72) {
            // 72 = Milvus common.security.defaultRootPassword 的长度上限
            throw new CloudPlatformException(EnumResponseType.ERROR, "新口令长度需在 8~72 位之间");
        }
        MiddlewarePasswordRequestDTO dto = new MiddlewarePasswordRequestDTO();
        dto.setClusterId(instance.getClusterId());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setInstanceId(instance.getId());
        dto.setNewPassword(password);
        dto.setTenantId(tenantId);
        client.changePassword(instance.getCode(), dto);
    }

    /** 只改显示名（台账字段），不动集群对象；重名不拦（显示名不唯一）。 */
    public PlatformMiddlewareInstance rename(String instanceId, String displayName, String tenantId) {
        PlatformMiddlewareInstance instance = requireInstance(instanceId, tenantId);
        if (isBlank(displayName)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "显示名不能为空");
        }
        instance.setDisplayName(displayName.trim());
        instance.setUpdatedAt(new Date());
        instances.updateById(instance);
        return instance;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseSpec(String specJson) {
        if (specJson == null || specJson.isBlank()) {
            return Map.of();
        }
        try {
            return jsonMapper.readValue(specJson, Map.class);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /**
     * 调整中间件规格。集群确认后仅补写实例台账，不重复下发变更。
     *
     * @param req 实例及本次规格变更
     * @param operator 操作人
     * @param tenantId 租户标识
     * @return 本次调整的操作记录标识
     * @throws CloudPlatformException 校验失败、集群拒绝操作或集群确认后无法确认规格台账同步
     */
    public Long scale(MiddlewareScaleRequest req, String operator, String tenantId) {
        PlatformMiddlewareInstance instance = requireInstance(req.getInstanceId(), tenantId);
        // 业务指标是单向开关：已经开着的实例再提交也不重复改 CR（避免白白滚动重启一次）
        Map<String, Object> spec = parseSpec(instance.getSpecJson());
        boolean enableMetrics = Boolean.TRUE.equals(req.getMetricsEnabled())
                && !Boolean.TRUE.equals(spec.get("metricsEnabled"));
        // 规格调整保留公共流程，只有补开指标时才会用到产品专属校验和配置。
        String code = instance.getCode();
        MiddlewareProductHandler product = code == null ? null : productHandlers.get(code);
        if (enableMetrics) {
            // 只有从未采集变成开启采集时才检查监控能力和产品限制。
            featureGuard.require(instance.getClusterId(), ComponentFeatureGuard.SERVICE_MONITOR, "开启中间件业务指标采集");
            if (product != null) {
                product.validateMetricsChange(req);
            }
        }
        PlatformMiddlewareOperation op = newOperation(instance, "SCALE", operator);
        try {
            // 保留原请求里的可空字段。勾选变更时再补全当前产品需要的历史配置。
            MiddlewareScaleRequestDTO dto = scaleRequest(req, instance, spec, tenantId, enableMetrics);
            if (enableMetrics && product != null) {
                // Helm 升级需要存量规格，Operator 产品不能因此带上旧的 PVC 容量。
                product.configureScale(dto, spec);
            }
            // 只有执行面明确确认后才回写 IK、指标和 Kibana。
            requireAcknowledged(client.scale(instance.getCode(), dto));
        } catch (RuntimeException e) {
            // 区分缺少执行确认和明确失败两种结果，已确认的台账回写另行处理。
            finish(op, e instanceof MiddlewareResultUnknownException ? UNKNOWN_STATUS : "FAILED",
                    FailureDiagnostics.businessMessage(e, "中间件规格调整失败，请核对实例状态"));
            throw e;
        }
        // 集群已确认。后续只核对并同步台账，任何回写异常都不得重新下发或改报集群执行失败。
        Map<String, Boolean> flags = scaleFlags(req, enableMetrics);
        if (!flags.isEmpty() && !syncScaleFlags(instance, tenantId, flags)) {
            throw unsyncedScale(op);
        }
        finish(op, "SUCCESS", null);
        return op.getId();
    }

    /** 规格调整复用创建时选择的镜像来源，Kibana 未传时保持现状。 */
    private MiddlewareScaleRequestDTO scaleRequest(MiddlewareScaleRequest req, PlatformMiddlewareInstance instance,
                                                  Map<String, Object> spec, String tenantId, boolean enableMetrics) {
        MiddlewareScaleRequestDTO dto = new MiddlewareScaleRequestDTO();
        // 读取创建快照中的镜像来源，扩容时仍按原有选择解析集群仓库。
        applyImageRegistry(dto, instance.getClusterId(), text(spec.get("imageSource")));
        dto.setClusterId(instance.getClusterId());
        dto.setCode(instance.getCode());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setReplicas(req.getReplicas());
        dto.setMode(instance.getMode());
        dto.setCpuRequest(req.getCpuRequest());
        dto.setCpuLimit(req.getCpuLimit());
        dto.setMemoryRequest(req.getMemoryRequest());
        dto.setMemoryLimit(req.getMemoryLimit());
        dto.setStorageSize(req.getStorageSize());
        dto.setIk(Boolean.TRUE.equals(req.getIk()));
        dto.setKibana(req.getKibana());
        dto.setInstanceId(instance.getId());
        dto.setMetricsEnabled(enableMetrics);
        dto.setTenantId(tenantId);
        return dto;
    }

    /** 保留 IK、指标、Kibana 的写入顺序。前两项只能开启，Kibana 的 false 表示明确关闭。 */
    private static Map<String, Boolean> scaleFlags(MiddlewareScaleRequest req, boolean enableMetrics) {
        Map<String, Boolean> flags = new LinkedHashMap<>();
        if (Boolean.TRUE.equals(req.getIk())) {
            flags.put("ik", true);
        }
        if (enableMetrics) {
            flags.put("metricsEnabled", true);
        }
        if (req.getKibana() != null) {
            flags.put("kibana", req.getKibana());
        }
        return flags;
    }

    /** 每次写入都包含前面的标记，最后一次成功即可确认整批。未确认时仅重试一次台账。 */
    private boolean syncScaleFlags(PlatformMiddlewareInstance instance, String tenantId, Map<String, Boolean> flags) {
        String id = instance.getId();
        try {
            Map<String, Object> spec = editableSpec(instance);
            boolean saved = false;
            for (Map.Entry<String, Boolean> flag : flags.entrySet()) {
                spec.put(flag.getKey(), flag.getValue());
                saved = writeScaleSpec(id, spec);
            }
            if (saved) {
                return true;
            }

            // 更新回执可能丢失。按原租户权限回读，先核对是否已落库，避免重复覆盖新配置。
            Map<String, Object> current = editableSpec(requireInstance(id, tenantId));
            if (current.entrySet().containsAll(flags.entrySet())) {
                return true;
            }
            current.putAll(flags);
            if (writeScaleSpec(id, current)) {
                return true;
            }
            // 重试仍未收到确认时，只再查询一次真实值，不继续写入。
            return editableSpec(requireInstance(id, tenantId)).entrySet().containsAll(flags.entrySet());
        } catch (RuntimeException failure) {
            log.warn("核对中间件实例 {} 规格台账失败，异常类型 {}", id, failure.getClass().getSimpleName());
            return false;
        }
    }

    /** 损坏的历史规格不能当作空配置回写，否则会丢失未参与本次变更的字段。 */
    private Map<String, Object> editableSpec(PlatformMiddlewareInstance instance) {
        if (isBlank(instance.getSpecJson())) {
            return new LinkedHashMap<>();
        }
        return jsonMapper.readValue(instance.getSpecJson(), new TypeReference<LinkedHashMap<String, Object>>() { });
    }

    /** 只提交变更列，不用之前加载的显示名或运行状态覆盖其他更新。 */
    private boolean writeScaleSpec(String id, Map<String, Object> spec) {
        PlatformMiddlewareInstance patch = new PlatformMiddlewareInstance();
        patch.setId(id);
        patch.setSpecJson(jsonMapper.writeValueAsString(spec));
        patch.setUpdatedAt(new Date());
        try {
            if (instances.updateById(patch) == 1) {
                return true;
            }
            log.warn("中间件实例 {} 规格台账更新行数异常", id);
        } catch (RuntimeException failure) {
            log.warn("中间件实例 {} 规格台账更新失败，异常类型 {}", id, failure.getClass().getSimpleName());
        }
        return false;
    }

    /** 操作记录保留集群成功事实，另向用户说明未确认的台账结果，避免重复操作。 */
    private CloudPlatformException unsyncedScale(PlatformMiddlewareOperation op) {
        String warning = "集群已确认规格变更，平台台账尚未确认同步，请核对实例配置，勿重复提交";
        log.error("中间件操作 {} 已执行，规格台账未确认同步", op.getId());
        try {
            // 已被其他流程置为终态的记录不能覆盖，也不能假定提示已写入。
            if (finish(op, "SUCCESS", warning) != 1) {
                log.warn("中间件操作记录 {} 未写入台账同步提示", op.getId());
            }
        } catch (RuntimeException failure) {
            // 数据库持续不可用时，记账失败不能掩盖集群已确认的事实。
            log.error("保存中间件操作记录 {} 失败，异常类型 {}", op.getId(), failure.getClass().getSimpleName());
        }
        return new CloudPlatformException(EnumResponseType.ERROR, warning);
    }

    private static String text(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /** 实例页删除：应用创建的实例归应用管，要在应用里移除依赖时选择删除。 */
    public Long delete(MiddlewareDeleteRequest req, String operator, String tenantId) {
        PlatformMiddlewareInstance instance = requireInstance(req.getInstanceId(), tenantId);
        if (!isBlank(instance.getAppId())) {
            // 来源应用已删除（或 app_id 残留）时没人能在应用里管它了，不拦：否则它永远删不掉
            String name = referenceGuard.appNames(List.of(instance.getAppId())).get(instance.getAppId());
            if (name != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "该实例由应用 " + name + " 创建，请在应用的依赖里移除并选择删除实例");
            }
        }
        // 被应用引用时拒绝：删掉它会让正在跑的应用连不上库
        referenceGuard.assertNotReferenced(instance.getId());
        return doDelete(instance, req, operator, tenantId);
    }

    /** 应用侧删除自己创建的实例（移除 CREATED 依赖并选择删除）：不过实例页的来源守卫，其它应用的引用仍然拦。 */
    public Long deleteForApp(String instanceId, String appId, String operator, String tenantId) {
        PlatformMiddlewareInstance instance = requireInstance(instanceId, tenantId);
        if (!appId.equals(instance.getAppId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该实例不是由此应用创建的");
        }
        referenceGuard.assertNotReferencedExcept(instance.getId(), appId);
        MiddlewareDeleteRequest req = new MiddlewareDeleteRequest();
        req.setInstanceId(instanceId);
        return doDelete(instance, req, operator, tenantId);
    }

    private void fillAppNames(List<PlatformMiddlewareInstance> rows) {
        Set<String> ids = new HashSet<>();
        rows.stream().map(PlatformMiddlewareInstance::getAppId).filter(i -> !isBlank(i)).forEach(ids::add);
        if (ids.isEmpty()) {
            return;
        }
        Map<String, String> names = referenceGuard.appNames(ids);
        rows.forEach(r -> r.setAppName(isBlank(r.getAppId()) ? null : names.get(r.getAppId())));
    }

    /** 执行实例删除并处理关联记录。 */
    private Long doDelete(PlatformMiddlewareInstance instance, MiddlewareDeleteRequest req, String operator,
                          String tenantId) {
        PlatformMiddlewareOperation op = newOperation(instance, "DELETE", operator);
        try {
            MiddlewareDeleteRequestDTO dto = new MiddlewareDeleteRequestDTO();
            dto.setClusterId(instance.getClusterId());
            dto.setCode(instance.getCode());
            dto.setNamespace(instance.getNamespace());
            dto.setName(instance.getName());
            dto.setKeepPvc(req.isKeepPvc());
            dto.setInstanceId(instance.getId());
            dto.setTenantId(tenantId);
            // 先请求集群删除，失败时不动暴露记录、桶或实例台账。
            requireAcknowledged(client.delete(instance.getCode(), dto));
            // 集群正常返回后再回收路由和端口，保留原有异常处理顺序。
            expose.cleanup(instance);

            // 实例已经删掉，再清外部对象存储（仅平台桶；用户自带的桶不碰）；失败只记日志
            Map<String, Object> spec = parseSpec(instance.getSpecJson());
            if (!req.isKeepPvc() && spec.get("objectStorageBucketId") instanceof String bucketId
                    && !bucketId.isBlank()) {
                MiddlewareBuckets.deleteQuietly(objectStorage, bucketId, operator);
            }

            instance.setStatus("DELETING");
            instance.setUpdatedAt(new Date());
            instance.setDeletedAt(new Date());
            instances.updateById(instance);
        } catch (RuntimeException e) {
            // 删除回执不明确时保留待核对状态，避免把未知结果报告为明确失败。
            finish(op, e instanceof MiddlewareResultUnknownException ? UNKNOWN_STATUS : "FAILED",
                    FailureDiagnostics.businessMessage(e, "中间件删除失败，请核对实例状态"));
            throw e;
        }
        // 已完成的集群操作不因后续记账异常改报执行失败。
        finish(op, "SUCCESS", null);
        return op.getId();
    }

    /** 操作记录按实例归属收窄：租户只能看自己实例的操作（operation id 是自增的，不能裸按主键取）。 */
    public PlatformMiddlewareOperation operation(Long id, String tenantId) {
        PlatformMiddlewareOperation op = operations.selectByPrimaryKey(id);
        if (op == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        if (tenantId != null) {
            PlatformMiddlewareInstance instance = instances.selectAccessibleById(op.getInstanceId(), tenantId);
            if (instance == null || !tenantId.equals(instance.getTenantId())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "无权查看该操作");
            }
        }
        return op;
    }

    /** 进程重启留下的 PENDING/RUNNING 操作会永久占锁：启动时回收。 */
    @EventListener(
            ApplicationReadyEvent.class)
    public void reapOnStartup() {
        cleanupStale(30);
    }

    /**
     * 运行期也要回收：create 请求被中断（客户端断开/线程被杀）时 {@code finish} 不会执行，
     * 那条 PENDING 的 {@code running_lock} 会让该实例永远"已有进行中的操作"、连删除都做不了。
     * 真集群验证踩过：只能靠重启 platform-api 才能解锁。
     */
    @Scheduled(
            fixedDelayString = "${platform.middleware.operation.cleanup-interval:5m}")
    public void reapStaleOperations() {
        cleanupStale(30);
    }

    /** 处理长时间未结束的中间件操作。 */
    public void cleanupStale(int minutes) {
        for (PlatformMiddlewareOperation op : operations.selectStaleRunning(minutes)) {
            op.setStatus("UNKNOWN");
            op.setMessage("操作超时（进程重启或 worker 丢失）");
            op.setFinishedAt(new Date());
            // 操作可能刚刚完成。创建超时也无法证明实例不存在，保留台账供实时状态查询核对。
            if (operations.updateById(op) != 1 || "CREATE".equals(op.getAction())) {
                continue;
            }
            // 其余操作仍沿用原来的未就绪实例处理。
            PlatformMiddlewareInstance instance = instances.selectByPrimaryKey(op.getInstanceId());
            if (instance != null && !"READY".equals(instance.getStatus())) {
                instance.setStatus("FAILED");
                instance.setMessage("操作超时，请重新创建或删除");
                instance.setUpdatedAt(new Date());
                instances.updateById(instance);
            }
        }
    }

    // ==================== 内部 ====================

    /** 该中间件的默认形态（画布建实例时没选形态就用它）。 */
    public String defaultMode(String code) {
        MiddlewareCatalog.Item item = catalog.require(code);
        return item.modes().isEmpty() ? null : item.modes().get(0).mode();
    }

    /** 现读一个实例的状态（应用编排等它 Ready 用）；实例已被删返回 DELETED。 */
    public String statusOf(String instanceId) {
        PlatformMiddlewareInstance instance = instances.selectByPrimaryKey(instanceId);
        if (instance == null || instance.getDeletedAt() != null) {
            return "DELETED";
        }
        // 单实例查询复用批量刷新逻辑，远端查询失败或缺少该实例时仍返回台账状态。
        refreshGroup(List.of(instance));
        return instance.getStatus();
    }

    private PlatformMiddlewareInstance requireInstance(String instanceId, String tenantId) {
        return get(instanceId, tenantId);
    }

    private void assertOwned(PlatformMiddlewareInstance instance, String tenantId) {
        if (tenantId != null && !tenantId.equals(instance.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无权操作该实例");
        }
        ownership.check(instance);
    }

    /** 缺 clusterId 时给明确错误，而不是让 k8s 调用抛出去变成「服务端异常」。 */
    private static void requireCluster(String clusterId) {
        if (isBlank(clusterId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择集群");
        }
    }

    private void requireOperatorReady(String clusterId, String code, String displayName) {
        MiddlewareOperatorStatusRequestDTO req = new MiddlewareOperatorStatusRequestDTO();
        req.setClusterId(clusterId);
        req.setCodes(List.of(code));
        MiddlewareOperatorStatusDTO status = client.operatorStatus(req).stream()
                .filter(s -> code.equals(s.getCode())).findFirst().orElse(null);
        if (status == null || !status.isAvailable()) {
            String reason = status == null || isBlank(status.getMessage())
                    ? "请管理员确认安装和运行状态" : status.getMessage();
            throw new CloudPlatformException(EnumResponseType.ERROR, displayName + " Operator 不可用，" + reason);
        }
    }

    private PlatformMiddlewareOperation newOperation(PlatformMiddlewareInstance instance, String action,
                                                     String operator) {
        PlatformMiddlewareOperation op = new PlatformMiddlewareOperation();
        op.setClusterId(instance.getClusterId());
        op.setInstanceId(instance.getId());
        op.setAction(action);
        op.setStatus("PENDING");
        op.setOperator(operator);
        op.setStartedAt(new Date());
        try {
            if (operations.insert(op) != 1 || op.getId() == null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "未能保存中间件操作记录，未下发集群操作");
            }
        } catch (DuplicateKeyException e) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该实例已有进行中的操作");
        }
        return op;
    }

    /** 仅更新待执行和运行中的操作，返回实际更新行数。 */
    private int finish(PlatformMiddlewareOperation op, String status, String message) {
        op.setStatus(status);
        op.setMessage(message);
        op.setFinishedAt(new Date());
        return operations.updateById(op);
    }

    /** 持久化 Operator 操作信息。 */
    private void persistOperator(String clusterId, MiddlewareOperatorStatusDTO status) {
        PlatformMiddlewareOperator row = operators.selectByClusterAndCode(clusterId, status.getCode());
        Date now = new Date();
        if (row == null) {
            row = new PlatformMiddlewareOperator();
            row.setId("mwo_" + UUID.randomUUID().toString().replace("-", "").substring(0, 16));
            row.setClusterId(clusterId);
            row.setCode(status.getCode());
            row.setChartVersion(status.getChartVersion());
            row.setStatus(status.isReady() ? "READY" : "FAILED");
            row.setMessage(status.getMessage());
            row.setInstalledAt(now);
            row.setUpdatedAt(now);
            operators.insert(row);
        } else {
            row.setChartVersion(status.getChartVersion());
            row.setStatus(status.isReady() ? "READY" : "FAILED");
            row.setMessage(status.getMessage());
            row.setUpdatedAt(now);
            operators.updateById(row);
        }
    }

    /** 扩缩容同款：重写 Pod 模板时镜像不能丢回上游 */
    private void applyImageRegistry(MiddlewareScaleRequestDTO dto, String clusterId, String imageSource) {
        if (ImageSource.of(imageSource)
                != ImageSource.PLATFORM) {
            return;
        }
        ImageRegistry registry = imageRegistry.resolve(clusterId);
        if (registry.enabled()) {
            dto.setImageRegistryHost(registry.host());
            dto.setImageRegistryProject(registry.project());
        }
    }

    /** 镜像来源：PLATFORM 且仓库可用时才把地址带上；harbor 组件那套例外与组件侧一致 */
    private void applyImageRegistry(MiddlewareCreateRequestDTO dto, String clusterId, String imageSource) {
        if (ImageSource.of(imageSource)
                != ImageSource.PLATFORM) {
            return;
        }
        ImageRegistry registry = imageRegistry.resolve(clusterId);
        if (!registry.enabled()) {
            return;
        }
        dto.setImageRegistryHost(registry.host());
        dto.setImageRegistryProject(registry.project());
    }

    /** 共同的开关即使当前产品不使用也要保存，保留旧快照的默认值和字段顺序。 */
    private String toSpecJson(MiddlewareCreateRequest req, Prepared prepared) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("mode", req.getMode());
        spec.put("replicas", req.getReplicas());
        spec.put("cpuRequest", req.getCpuRequest());
        spec.put("cpuLimit", req.getCpuLimit());
        spec.put("memoryRequest", req.getMemoryRequest());
        spec.put("memoryLimit", req.getMemoryLimit());
        spec.put("storageSize", req.getStorageSize());
        spec.put("storageClass", req.getStorageClass());
        spec.put("version", req.getVersion());
        spec.put("imageSource", ImageSource.of(req.getImageSource()).name());
        // 连接方式要按它决定 http/https（只有 ES/Kibana 用得到）
        spec.put("tls", !Boolean.FALSE.equals(req.getTls()));
        // 业务指标开关（默认关）：详情页据此决定是否展示业务指标、接口是否去查
        spec.put("metricsEnabled", Boolean.TRUE.equals(req.getMetricsEnabled()));
        // IK 分词器（只有 ES 用得到）：编辑弹窗靠它回显「已安装」
        spec.put("ik", Boolean.TRUE.equals(req.getIk()));
        // Kibana（只有 ES 用得到）：编辑里可开可关，所以是双向记录
        spec.put("kibana", Boolean.TRUE.equals(req.getKibana()));
        // 产品可追加存储位置等配置，凭据只通过下发请求传递。
        prepared.writeSpec(req, spec);
        // 开没开鉴权决定详情页怎么描述连接方式、用户页签是否出现 —— 与对象存储无关，任何 code 都要记
        spec.put("authEnabled", Boolean.TRUE.equals(req.getAuthEnabled()));
        return jsonMapper.writeValueAsString(spec);
    }

    private static String randomPassword() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static MiddlewareOperatorStatusRequestDTO statusRequest(String clusterId) {
        MiddlewareOperatorStatusRequestDTO req = new MiddlewareOperatorStatusRequestDTO();
        req.setClusterId(clusterId);
        return req;
    }
}
