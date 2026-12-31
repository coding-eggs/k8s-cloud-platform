package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppInitRequestDTO;
import com.coding.common.models.app.AppInitResultDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationReferenceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformApplicationReference;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.app.AppInitSupport;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppDependencyRequest;
import com.coding.platformapi.models.AppOverviewView;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;

/**
 * 应用依赖：只读视图（连接信息、就绪状态）+ 生命周期（添加 / 移除 / 初始化）。
 *
 * <p>连接信息只从 {@code MiddlewareService.connection().getInfo()} 取，不在别处拼。
 * 发布流程从不创建实例、不跑初始化：这两件事只在这里、由用户显式触发。
 */
@Slf4j
@Service
public class AppDependencyService {

    static final String MIDDLEWARE = "MIDDLEWARE";
    static final String EXTERNAL = "EXTERNAL";
    private static final String DEGRADED = "DEGRADED";

    private static final Pattern KEY = Pattern.compile("^[a-z]([a-z0-9-]{0,18}[a-z0-9])?$");
    private static final Pattern HOST = Pattern.compile(
            "^(?=.{1,253}$)[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?(\\.[A-Za-z0-9]([A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*$");
    private static final Pattern INDEX_PATH = Pattern.compile("^/[A-Za-z0-9._~:,*+@=%/-]*$");
    private static final List<String> RESERVED_SUFFIXES = List.of("-env", "-secret", "-headless", "-files");
    private static final Set<String> PROTOCOLS = Set.of(
            "mysql", "postgresql", "redis", "kafka", "rabbitmq", "elasticsearch", "nacos", "milvus");
    private static final Set<String> EXTERNAL_FIELDS = Set.of(
            "protocol", "host", "port", "secretName", "usernameKey", "passwordKey");
    /** 占位行创建后多久内算「创建请求可能还在飞」 */
    private static final long CREATE_IN_FLIGHT_MILLIS = 5 * 60 * 1000L;
    private static final int LOG_MAX = 20_000;
    private static final int LOG_VIEW = 4_000;

    private final PlatformApplicationMapper apps;
    private final PlatformAppServiceMapper services;
    private final PlatformAppDependencyMapper dependencies;
    private final PlatformAppReleaseMapper releases;
    private final PlatformAppExecutionMapper executions;
    private final PlatformMiddlewareInstanceMapper instances;
    private final PlatformApplicationReferenceMapper references;
    private final MiddlewareService middleware;
    private final K8sAppClient client;
    private final Executor initExecutor;
    private final AppExecutionAuthorization executionAuthorization;
    private final AppCopyBindings copyBindings;
    /**
     * 销毁时要关的线程池：注入的 Executor 是 ExecutorService 就关（生产路径由 newInitPool 创建，归本 bean 所有）；
     * 测试注入的 Runnable::run 不是 ExecutorService，为 null，不关。
     */
    private final ExecutorService ownedPool;

    /**
     * 为依赖初始化创建专用线程池，最多并行执行 4 项，另可排队 16 项。服务销毁时关闭该线程池。
     *
     * @param apps 核实应用存在且归属当前租户
     * @param services 核对服务键和依赖引用
     * @param dependencies 保存依赖配置和初始化进度
     * @param releases 读取已发布版本的依赖快照
     * @param executions 检查应用是否有活动的发布任务
     * @param instances 查询与应用关联的中间件实例
     * @param references 维护应用对外部资源的引用记录
     * @param middleware 管理托管实例并获取连接信息
     * @param client 同步依赖凭据并在集群中执行初始化
     * @param copyBindings 校验或清除复制应用时留下的依赖绑定
     * @param executionAuthorization 异步执行时复核并恢复应用操作身份
     */
    @Autowired
    public AppDependencyService(PlatformApplicationMapper apps, PlatformAppServiceMapper services,
                                PlatformAppDependencyMapper dependencies, PlatformAppReleaseMapper releases,
                                PlatformAppExecutionMapper executions, PlatformMiddlewareInstanceMapper instances,
                                PlatformApplicationReferenceMapper references, MiddlewareService middleware,
                                K8sAppClient client, AppCopyBindings copyBindings, AppExecutionAuthorization executionAuthorization) {
        this(apps, services, dependencies, releases, executions, instances, references, middleware, client, copyBindings,
                newInitPool(), executionAuthorization);
    }

    /** 全局并发上限 4、排队 16，再多直接拒绝：每个初始化最长占一个线程 10 分钟。 */
    private static ThreadPoolExecutor newInitPool() {
        AtomicInteger n = new AtomicInteger();
        return new ThreadPoolExecutor(4, 4, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(16), r -> {
            Thread t = new Thread(r, "app-dependency-init-" + n.incrementAndGet());
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    void shutdown() {
        if (ownedPool != null) {
            // 中断后遗留的尝试由任一实例的超时清扫回收。
            ownedPool.shutdownNow();
        }
    }

    AppDependencyService(PlatformApplicationMapper apps, PlatformAppServiceMapper services,
                         PlatformAppDependencyMapper dependencies, PlatformAppReleaseMapper releases,
                         PlatformAppExecutionMapper executions, PlatformMiddlewareInstanceMapper instances,
                         PlatformApplicationReferenceMapper references, MiddlewareService middleware,
                         K8sAppClient client, AppCopyBindings copyBindings, Executor initExecutor, AppExecutionAuthorization executionAuthorization) {
        this.executionAuthorization = executionAuthorization;
        this.copyBindings = copyBindings;
        this.apps = apps;
        this.services = services;
        this.dependencies = dependencies;
        this.releases = releases;
        this.executions = executions;
        this.instances = instances;
        this.references = references;
        this.middleware = middleware;
        this.client = client;
        this.initExecutor = initExecutor;
        this.ownedPool = initExecutor instanceof ExecutorService es ? es : null;
    }

    /**
     * 列出应用的依赖项。
     *
     * @param appId 应用标识
     */
    public List<PlatformAppDependency> list(String appId) {
        return dependencies.selectByApp(appId);
    }

    /**
     * 查询应用可用的依赖连接。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     */
    public Map<String, ConnInfo> connections(String appId, String tenantId) {
        // 校验应用归属并取得实际部署命名空间，供解析连接中的凭据引用。
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        // 将应用依赖列表和目标命名空间一起传入，生成当前应用可使用的连接信息。
        return connectionsOf(list(appId), tenantId, appId, app.getNamespace());
    }

    /**
     * 依赖 key → 连接信息。{@code appId} / {@code appNamespace} 用于判断实例是否在别的命名空间：
     * 跨命名空间的凭据 Secret 不能直接引用，这里把 {@code secretName} 改写成「复制到应用命名空间后的名字」。
     *
     * <p>appId 必须由调用方给：渲染侧的依赖来自发布快照（{@code AppSnapshot} 不存 appId），
     * 和对账侧（数据库行）必须是同一个值，否则两边算出两个不同的副本名。
     *
     * <p>任何一个依赖取不到连接信息都抛错并点名：静默跳过会让引用变成「不存在」这种误导的报错。
     */
    public Map<String, ConnInfo> connectionsOf(List<PlatformAppDependency> deps, String tenantId,
                                               String appId, String appNamespace) {
        Map<String, ConnInfo> out = new LinkedHashMap<>();
        for (PlatformAppDependency dep : deps) {
            ConnInfo info;
            try {
                info = EXTERNAL.equals(dep.getType())
                        ? externalInfo(dep) : middlewareInfo(dep, tenantId, appId, appNamespace);
            } catch (CloudPlatformException e) {
                throw new CloudPlatformException(e.getCode(), "依赖 " + dep.getDepKey() + " 无法读取连接信息：" + e.getMessage(), e);
            } catch (RuntimeException e) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "依赖 " + dep.getDepKey() + " 的连接信息暂时不可用，请稍后重试");
            }
            if (info != null) {
                out.put(dep.getDepKey(), info);
            }
        }
        return out;
    }

    /** 依赖 key → 状态（READY / 中间件状态 / EXTERNAL / UNKNOWN）。 */
    public Map<String, String> statusOf(List<PlatformAppDependency> deps) {
        Map<String, String> out = new LinkedHashMap<>();
        for (PlatformAppDependency dep : deps) {
            out.put(dep.getDepKey(), statusOf(dep));
        }
        return out;
    }

    /**
     * 挡发布的依赖，每条一句话且含依赖名；空列表 = 可以发布。EXTERNAL 不探测，视为就绪。
     * DEGRADED 不挡：Pod 已有、连接地址和 Secret 都在，只是没全部就绪 / 附属组件或 Operator 有告警，见 {@link #degraded}。
     */
    public List<String> notReady(List<PlatformAppDependency> deps) {
        List<String> out = new ArrayList<>();
        for (PlatformAppDependency dep : deps) {
            if (EXTERNAL.equals(dep.getType())) {
                continue;
            }
            String status = statusOf(dep);
            if (!"READY".equals(status) && !DEGRADED.equals(status)) {
                out.add("依赖 " + dep.getDepKey() + " 未就绪（当前状态 " + status + "）");
            }
        }
        return out;
    }

    /** 降级中的依赖：不挡发布，作为预览警告提示。 */
    public List<String> degraded(List<PlatformAppDependency> deps) {
        List<String> out = new ArrayList<>();
        for (PlatformAppDependency dep : deps) {
            if (!EXTERNAL.equals(dep.getType()) && DEGRADED.equals(statusOf(dep))) {
                out.add("依赖 " + dep.getDepKey() + " 处于降级状态，发布不受阻，但引用它的服务启动后可能连接不稳定");
            }
        }
        return out;
    }

    private String statusOf(PlatformAppDependency dep) {
        if (EXTERNAL.equals(dep.getType())) {
            return "EXTERNAL";
        }
        if (dep.getInstanceId() == null || dep.getInstanceId().isBlank()) {
            return "NO_INSTANCE";
        }
        try {
            String s = middleware.statusOf(dep.getInstanceId());
            return s == null ? "UNKNOWN" : s;
        } catch (RuntimeException e) {
            return "UNKNOWN";
        }
    }

    private ConnInfo middlewareInfo(PlatformAppDependency dep, String tenantId, String appId, String appNamespace) {
        if (dep.getInstanceId() == null || dep.getInstanceId().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "依赖 " + dep.getDepKey() + " 还没有关联的中间件实例");
        }
        MiddlewareConnectionDTO dto = middleware.connection(dep.getInstanceId(), tenantId);
        ConnInfo info = dto == null ? null : dto.getInfo();
        if (info == null || info.getSecretName() == null || info.getSecretName().isBlank()
                || dto.getNamespace() == null
                || appNamespace == null || appNamespace.equals(dto.getNamespace())) {
            return info;
        }
        // 跨命名空间：secretKeyRef 不能跨 ns，引用的是复制到应用命名空间的那份（发布/初始化前同步）
        info.setSecretNamespace(dto.getNamespace());
        info.setSecretName(mirrorSecretName(appId, dep.getDepKey(), info.getSecretName()));
        return info;
    }

    /**
     * 跨命名空间依赖的凭据副本名：{@code mwdep-<应用>-<依赖名>-<源 Secret>}。
     *
     * <p>带应用和依赖名，同一命名空间里两个应用绑同一个实例（或不同命名空间的同名实例）都不会撞车；
     * 超长时退化成短哈希（Secret 名上限 253）。应用 id 里不在 {@code [a-z0-9.-]} 的字符（如 {@code _}）
     * 不能出现在 Secret 名里，换成 {@code -}。
     */
    static String mirrorSecretName(String appId, String depKey, String sourceName) {
        return AppDependencySecretRequestDTO.mirrorSecretName(appId, depKey, sourceName);
    }

    /**
     * 把跨命名空间依赖的凭据 Secret 对齐到应用命名空间（每次发布 / 初始化前）。
     *
     * <p>清单覆盖应用的**全部**已绑定依赖：只清「依赖已经不在」的副本，不会因为某次发布没勾某些服务
     * 就把线上还在用的凭据删掉。连「没有跨 ns 依赖」也照常调一次——空清单等于清理，不留孤儿副本。
     * 本次引用的依赖必须解析成功，未引用的只保留副本。清单不完整时跳过清理。
     */
    public void ensureMirrorSecrets(PlatformApplication app, Set<String> requiredKeys) {
        if (app == null) {
            return;
        }
        Set<String> required = requiredKeys == null ? Set.of() : requiredKeys;
        boolean incomplete = false;
        List<AppDependencySecretRequestDTO.Copy> copies = new ArrayList<>();
        for (PlatformAppDependency dep : dependencies.selectByApp(app.getId())) {
            if (!MIDDLEWARE.equals(dep.getType())) {
                continue;
            }
            // 必需依赖缺失时阻止发布，可选依赖读取不完整时保留已有副本。
            MiddlewareConnectionDTO dto = mirrorConnection(app, dep, required);
            if (dto == null) {
                incomplete = true;
                continue;
            }
            ConnInfo info = dto.getInfo();
            if (info.getSecretName() == null || info.getSecretName().isBlank() || dto.getNamespace().equals(app.getNamespace())) {
                continue;
            }
            AppDependencySecretRequestDTO.Copy copy = AppDependencySecretRequestDTO.Copy.of(dto.getNamespace(), info.getSecretName(),
                    mirrorSecretName(app.getId(), dep.getDepKey(), info.getSecretName()),
                    required.contains(dep.getDepKey()));
            copy.setDependencyKey(dep.getDepKey());
            copies.add(copy);
        }
        // 即使没有新副本也要同步，由完整性标记决定是否能清理旧副本。
        syncMirrorSecrets(app, copies, incomplete);
    }

    /** 按应用租户读取连接。仅可选依赖允许返回空，调用方据此禁止清理旧副本。 */
    private MiddlewareConnectionDTO mirrorConnection(PlatformApplication app, PlatformAppDependency dep,
                                                      Set<String> required) {
        if (dep.getInstanceId() == null || dep.getInstanceId().isBlank()) {
            if (required.contains(dep.getDepKey())) {
                throw error("依赖 " + dep.getDepKey() + " 还没有关联实例");
            }
            return null;
        }
        MiddlewareConnectionDTO dto;
        try {
            dto = middleware.connection(dep.getInstanceId(), app.getTenantId());
        } catch (RuntimeException e) {
            if (required.contains(dep.getDepKey())) {
                throw error("无法读取依赖 " + dep.getDepKey() + " 的连接信息，请核对实例和命名空间归属");
            }
            return null;
        }
        if (dto == null || dto.getInfo() == null || dto.getNamespace() == null || dto.getNamespace().isBlank()) {
            if (required.contains(dep.getDepKey())) {
                throw error("依赖 " + dep.getDepKey() + " 缺少连接信息");
            }
            return null;
        }
        return dto;
    }

    void clearMirrorSecrets(PlatformApplication app) {
        syncMirrorSecrets(app, List.of(), false);
    }

    private void syncMirrorSecrets(PlatformApplication app, List<AppDependencySecretRequestDTO.Copy> copies, boolean incomplete) {
        AppDependencySecretRequestDTO req = new AppDependencySecretRequestDTO();
        req.setClusterId(app.getClusterId());
        req.setContext(AppExecutionContext.from(app));
        req.setNamespace(app.getNamespace());
        req.setAppId(app.getId());
        req.setCopies(copies);
        req.setSkipPrune(incomplete);
        // 同步凭据副本时一并传递是否允许清理，来源不完整时保留已有副本。
        client.syncDependencySecrets(req);
    }

    private ConnInfo externalInfo(PlatformAppDependency dep) {
        if (dep.getExternalJson() == null || dep.getExternalJson().isBlank()) {
            return null;
        }
        JsonNode n = AppSnapshot.JSON.readTree(dep.getExternalJson());
        ConnInfo info = new ConnInfo();
        info.setProtocol(text(n, "protocol"));
        info.setHost(text(n, "host"));
        info.setPort(n.hasNonNull("port") ? n.get("port").asInt() : null);
        // 外部连接保存 Secret 名称和字段键，初始化时据此引用凭据。
        info.setSecretName(text(n, "secretName"));
        info.setUsernameKey(text(n, "usernameKey"));
        info.setPasswordKey(text(n, "passwordKey"));
        return info;
    }

    private static String text(JsonNode n, String field) {
        return n.hasNonNull(field) && !n.get(field).asString().isBlank() ? n.get(field).asString() : null;
    }

    // ================================================================== 添加

    /**
     * 添加应用依赖关系。
     *
     * @param req 应用标识、依赖键及外部依赖或中间件的配置
     * @param operator 发起添加操作的用户标识，创建中间件时传给实例服务
     * @param tenantId 租户标识
     */
    public AppOverviewView.DependencyRow add(AppDependencyRequest req, String operator, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        String key = req.getKey();
        assertValidKey(key);
        assertKeyFree(app, key);
        if (EXTERNAL.equals(req.getType())) {
            copyBindings.checkDependency(app.getId(), key, EXTERNAL, null);
            return addExternal(app, key, req);
        }
        if (!MIDDLEWARE.equals(req.getType())) {
            throw error("依赖类型只能是 MIDDLEWARE 或 EXTERNAL");
        }
        if ("BIND".equals(req.getSource())) {
            return addBound(app, key, req);
        }
        if ("CREATE".equals(req.getSource())) {
            copyBindings.checkDependency(app.getId(), key, MIDDLEWARE, req.getCode());
            return addCreated(app, key, req, operator);
        }
        throw error("中间件依赖的来源只能是 CREATE 或 BIND");
    }

    private AppOverviewView.DependencyRow addExternal(PlatformApplication app, String key, AppDependencyRequest req) {
        Map<String, Object> external = validateExternal(req.getExternal());
        PlatformAppDependency row = newRow(app, key, EXTERNAL, null);
        row.setExternalJson(AppSnapshot.JSON.writeValueAsString(external));
        insertOrConflict(row, key);
        return view(row);
    }

    private AppOverviewView.DependencyRow addBound(PlatformApplication app, String key, AppDependencyRequest req) {
        String instanceId = req.getInstanceId();
        PlatformMiddlewareInstance inst = instanceId == null || instanceId.isBlank()
                ? null : instances.selectAccessibleById(instanceId, app.getTenantId());
        if (inst == null || inst.getDeletedAt() != null) {
            throw error("要绑定的中间件实例不存在");
        }
        if (!app.getTenantId().equals(inst.getTenantId())) {
            throw error("不能绑定别的租户的实例");
        }
        if (!app.getClusterId().equals(inst.getClusterId())) {
            throw error("只能绑定同一集群里的实例");
        }
        for (PlatformAppDependency other : dependencies.selectByApp(app.getId())) {
            if (instanceId.equals(other.getInstanceId())) {
                throw error("该实例已经是依赖 " + other.getDepKey());
            }
        }
        copyBindings.checkDependency(app.getId(), key, MIDDLEWARE, inst.getCode());
        PlatformAppDependency row = newRow(app, key, MIDDLEWARE, "BOUND");
        row.setInstanceId(instanceId);
        insertOrConflict(row, key);
        try {
            addReference(app.getId(), key, instanceId);
        } catch (RuntimeException e) {
            dependencies.deleteById(row.getId());
            throw e;
        }
        return view(row);
    }

    /**
     * 先写占位行占住 key（唯一键挡并发重复），再建实例：重复添加只会有一个走到 create。
     * create 失败就撤掉占位行，用户可以直接重试。
     */
    private AppOverviewView.DependencyRow addCreated(PlatformApplication app, String key, AppDependencyRequest req,
                                                     String operator) {
        if (req.getCode() == null || req.getCode().isBlank()) {
            throw error("请选择中间件类型");
        }
        PlatformAppDependency row = newRow(app, key, MIDDLEWARE, "CREATED");
        insertOrConflict(row, key);
        try {
            MiddlewareCreateRequest create = new MiddlewareCreateRequest();
            create.setClusterId(app.getClusterId());
            create.setNamespace(app.getNamespace());
            create.setCode(req.getCode());
            create.setMode(req.getShape() == null || req.getShape().isBlank()
                    ? middleware.defaultMode(req.getCode()) : req.getShape());
            create.setVersion(req.getVersion());
            create.setReplicas(req.getReplicas());
            create.setDisplayName("应用 " + app.getSlug() + " · " + key);
            create.setCpuRequest(req.getCpuRequest());
            create.setCpuLimit(req.getCpuLimit());
            create.setMemoryRequest(req.getMemoryRequest());
            create.setMemoryLimit(req.getMemoryLimit());
            create.setStorageSize(req.getStorageSize());
            create.setStorageClass(req.getStorageClass());
            create.setAppId(app.getId());
            create.setAppNodeId(key);
            middleware.create(create, operator, app.getTenantId());
        } catch (RuntimeException e) {
            removePlaceholder(row);
            throw e;
        }
        PlatformMiddlewareInstance created = createdInstanceOf(app.getId(), key);
        if (created == null) {
            // 不能让用户据此重新添加：再建一个就是第二个实例。移除依赖时会按「应用+依赖名」找回这个实例。
            throw error("实例创建请求已提交，但暂时没有查到台账记录。依赖 " + key
                    + " 保持占位，请稍后刷新；不要重新添加同名依赖，需要放弃时直接移除它（会一并处理已创建的实例）");
        }
        row.setInstanceId(created.getId());
        row.setUpdatedAt(new Date());
        if (dependencies.updateById(row) == 0) {
            // 占位行在创建期间被移除：实例已经建出来了，转交中间件模块，别留一个带应用来源却删不掉的实例
            instances.clearApp(created.getId());
            throw error("依赖 " + key + " 在创建期间被移除；已创建的实例 " + created.getId()
                    + " 已转交中间件模块管理，可在实例页使用或删除");
        }
        addReference(app.getId(), key, created.getId());
        return view(row);
    }

    /** 按「应用 + 依赖名」找 CREATED 依赖建出的实例（add 收尾与 remove 兜底共用）。 */
    private PlatformMiddlewareInstance createdInstanceOf(String appId, String key) {
        return instances.selectLatestByAppNode(appId, key);
    }

    private void removePlaceholder(PlatformAppDependency row) {
        try {
            dependencies.deleteById(row.getId());
        } catch (RuntimeException cleanup) {
            log.warn("依赖占位行清理失败 app={} key={}", row.getAppId(), row.getDepKey(),
                    FailureDiagnostics.diagnostic(cleanup));
        }
    }

    private void insertOrConflict(PlatformAppDependency row, String key) {
        try {
            dependencies.insert(row);
        } catch (DuplicateKeyException e) {
            throw error("依赖 " + key + " 已存在");
        }
    }

    private PlatformAppDependency newRow(PlatformApplication app, String key, String type, String ownership) {
        PlatformAppDependency row = new PlatformAppDependency();
        row.setAppId(app.getId());
        row.setDepKey(key);
        row.setType(type);
        row.setOwnership(ownership);
        row.setCreatedAt(new Date());
        row.setUpdatedAt(new Date());
        return row;
    }

    private void addReference(String appId, String key, String instanceId) {
        PlatformApplicationReference ref = new PlatformApplicationReference();
        ref.setAppId(appId);
        ref.setNodeId(key);
        ref.setRefType(ApplicationReferenceGuard.MIDDLEWARE_INSTANCE);
        ref.setRefId(instanceId);
        ref.setCreatedAt(new Date());
        references.insert(ref);
    }

    /** key 与服务共用一个命名空间：待删除的服务行、线上或进行中快照里的服务都算占用。 */
    private void assertKeyFree(PlatformApplication app, String key) {
        if (dependencies.selectByKey(app.getId(), key) != null) {
            throw error("依赖 " + key + " 已存在");
        }
        if (services.selectByKey(app.getId(), key) != null) {
            throw error("名称 " + key + " 已被服务占用");
        }
        for (AppSnapshot snap : snapshotsOf(app)) {
            if (snap.services().containsKey(key)) {
                throw error("名称 " + key + " 已被服务占用（线上或进行中的发布里还有同名服务）");
            }
        }
    }

    private static void assertValidKey(String key) {
        if (key == null || !KEY.matcher(key).matches()) {
            throw error("依赖名需为小写字母开头的 DNS 标签（小写字母、数字、连字符，至多 20 位）");
        }
        for (String suffix : RESERVED_SUFFIXES) {
            if (key.endsWith(suffix)) {
                throw error("依赖名不能以 " + suffix + " 结尾");
            }
        }
    }

    /** 白名单校验：多出来的字段一律拒绝（疑似口令的字段单独提示），报错里不回显字段值。 */
    static Map<String, Object> validateExternal(Map<String, Object> raw) {
        if (raw == null || raw.isEmpty()) {
            throw error("请填写外部连接信息");
        }
        for (String field : raw.keySet()) {
            if (EXTERNAL_FIELDS.contains(field)) {
                continue;
            }
            String lower = field.toLowerCase();
            if (lower.contains("pass") || lower.contains("pwd") || lower.contains("secret")
                    || lower.contains("token") || lower.contains("credential") || lower.contains("key")) {
                throw error("不接收明文口令或密钥（字段 " + field + "）；请把口令放进 Secret，这里只填 secretName 与键名");
            }
            throw error("不支持的字段：" + field);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        if (!(raw.get("protocol") instanceof String) || !(raw.get("host") instanceof String)) {
            throw error("protocol 与 host 需为字符串");
        }
        String protocol = str(raw.get("protocol"));
        if (!PROTOCOLS.contains(protocol)) {
            throw error("protocol 只能是 " + String.join(" / ", new TreeSet<>(PROTOCOLS)));
        }
        out.put("protocol", protocol);
        String host = str(raw.get("host")).trim();
        if (host.isBlank()) {
            throw error("请填写外部地址 host");
        }
        if (!HOST.matcher(host).matches()) {
            throw error("host 只能是主机名或 IPv4 地址，不要带协议、端口、路径或 user:pass@");
        }
        out.put("host", host);
        if (raw.get("port") != null) {
            if (!(raw.get("port") instanceof Number n) || n.intValue() < 1 || n.intValue() > 65535
                    || n.doubleValue() != n.intValue()) {
                throw error("port 需为 1-65535 的整数");
            }
            out.put("port", n.intValue());
        }
        for (String f : List.of("secretName", "usernameKey", "passwordKey")) {
            Object v = raw.get(f);
            if (v == null || str(v).isBlank()) {
                continue;
            }
            if (!(v instanceof String)) {
                throw error(f + " 需为字符串");
            }
            out.put(f, str(v));
        }
        if ((out.containsKey("passwordKey") || out.containsKey("usernameKey")) && !out.containsKey("secretName")) {
            throw error("填写了键名就必须同时填写 secretName");
        }
        return out;
    }

    // ================================================================== 修改

    /**
     * 只改外部连接的地址 / 端口 / Secret 登记；依赖名、类型、协议不可改。中间件依赖的规格在实例页改。
     *
     * <p>不改线上：引用它的服务在下次发布时才用上新值，届时它们被列为待发布、且必须一并勾选
     * （{@link com.coding.platformapi.app.AppPending#changedDependencies}）。
     * 去掉字段（端口、用户名键、密码键）时，仍引用该字段的服务会在发布预览里被拦下，与「引用不存在的字段」同一条路径。
     */
    public AppOverviewView.DependencyRow update(AppDependencyRequest req, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        PlatformAppDependency row = req.getKey() == null ? null : dependencies.selectByKey(app.getId(), req.getKey());
        if (row == null) {
            throw error("依赖不存在：" + req.getKey());
        }
        if (!EXTERNAL.equals(row.getType())) {
            throw error("只有外部连接可以修改；中间件依赖的规格请到中间件实例页修改");
        }
        Map<String, Object> external = validateExternal(req.getExternal());
        Map<String, Object> before = AppSnapshot.scrubExternal(row.getExternalJson());
        if (before != null && before.get("protocol") != null
                && !before.get("protocol").equals(external.get("protocol"))) {
            throw error("协议不能修改；要换协议请新增一个依赖");
        }
        PlatformAppDependency patch = new PlatformAppDependency();
        patch.setId(row.getId());
        patch.setExternalJson(AppSnapshot.JSON.writeValueAsString(external));
        patch.setUpdatedAt(new Date());
        if (dependencies.updateById(patch) == 0) {
            throw error("依赖 " + row.getDepKey() + " 已被移除");
        }
        row.setExternalJson(patch.getExternalJson());
        return view(row);
    }

    // ================================================================== 移除

    /**
     * 移除应用依赖关系。
     *
     * @param req 应用标识、依赖键及移除依赖时是否一并删除应用创建的中间件实例
     * @param operator 发起本次操作的用户标识
     * @param tenantId 租户标识
     */
    public void remove(AppDependencyRequest req, String operator, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        PlatformAppDependency row = req.getKey() == null ? null : dependencies.selectByKey(app.getId(), req.getKey());
        if (row == null) {
            throw error("依赖不存在：" + req.getKey());
        }
        String key = row.getDepKey();
        if ("RUNNING".equals(row.getInitStatus())) {
            throw error("依赖 " + key + " 正在初始化，请等它结束再移除");
        }
        String instanceId = row.getInstanceId();
        if (MIDDLEWARE.equals(row.getType()) && "CREATED".equals(row.getOwnership()) && instanceId == null) {
            // 没写 instance_id 有两种可能：创建请求还在飞，或者创建成功但回填失败。
            // 以占位行的创建时间判断：窗口内当作在飞（中间件创建是同步调用，几十秒内结束），拒绝；
            // 窗口外按「应用+依赖名」找回实例，当作已关联处理。
            if (row.getCreatedAt() != null
                    && System.currentTimeMillis() - row.getCreatedAt().getTime() < CREATE_IN_FLIGHT_MILLIS) {
                throw error("依赖 " + key + " 正在创建中（创建请求发出不足 5 分钟、尚未关联实例），请稍后再移除");
            }
            PlatformMiddlewareInstance found = createdInstanceOf(app.getId(), key);
            if (found != null) {
                instanceId = found.getId();
            }
        }
        TreeSet<String> users = new TreeSet<>();
        for (PlatformAppService svc : services.selectByApp(app.getId())) {
            // 解析仍要保留的服务草稿，收集环境变量或配置文件中引用目标依赖的服务。
            if (!Boolean.TRUE.equals(svc.getPendingDelete())
                    && AppServiceDesired.references(AppSnapshot.parseMap(svc.getDesiredJson())).contains(key)) {
                users.add(svc.getServiceKey());
            }
        }
        // 草稿已移除引用时，还要核对线上和正在执行的发布快照。
        for (AppSnapshot snap : snapshotsOf(app)) {
            snap.services().forEach((name, desired) -> {
                if (AppServiceDesired.references(desired).contains(key)) {
                    users.add(name);
                }
            });
        }
        if (!users.isEmpty()) {
            throw error("依赖 " + key + " 仍被服务 " + String.join("、", users)
                    + " 引用（期望配置、线上或进行中的发布），请先去掉引用并发布");
        }
        if (MIDDLEWARE.equals(row.getType()) && instanceId != null) {
            if ("CREATED".equals(row.getOwnership())) {
                PlatformMiddlewareInstance inst = instances.selectByPrimaryKey(instanceId);
                boolean alreadyGone = inst == null || inst.getDeletedAt() != null;
                if (alreadyGone) {
                    // 实例已经被删（中间件页或上一次移除只做了一半）：目标状态已达成，继续清依赖行
                    log.info("依赖 {} 的实例 {} 已不存在，跳过删除", key, instanceId);
                } else if (Boolean.TRUE.equals(req.getDeleteInstance())) {
                    middleware.deleteForApp(instanceId, app.getId(), operator, app.getTenantId());
                } else {
                    // 先转交再删行：反过来的话转交失败会留下一个谁也删不掉的实例
                    instances.clearApp(instanceId);
                }
            }
            references.deleteByAppAndRef(app.getId(), ApplicationReferenceGuard.MIDDLEWARE_INSTANCE, instanceId);
        }
        copyBindings.forgetDependency(app.getId(), key);
        dependencies.deleteById(row.getId());
    }

    /** 删除应用时：CREATED 实例保留并转交中间件模块（不静默删数据），清引用行与依赖行。 */
    public void detachForAppDelete(String appId) {
        // 按 app_id 一条语句清：旧画布建的、没有依赖行的实例，和占位后没回填 instance_id 的实例也一并转交
        instances.clearByApp(appId);
        for (PlatformAppDependency dep : dependencies.selectByApp(appId)) {
            dependencies.deleteById(dep.getId());
        }
        references.deleteByApp(appId);
    }

    private List<AppSnapshot> snapshotsOf(PlatformApplication app) {
        List<AppSnapshot> out = new ArrayList<>();
        addSnapshot(out, app.getId(), app.getLiveReleaseNo());
        PlatformAppExecution active = executions.selectActiveByApp(app.getId());
        if (active != null) {
            addSnapshot(out, app.getId(), active.getReleaseNo());
        }
        return out;
    }

    private void addSnapshot(List<AppSnapshot> out, String appId, Integer releaseNo) {
        if (releaseNo == null || releaseNo <= 0) {
            return;
        }
        PlatformAppRelease release = releases.selectByNo(appId, releaseNo);
        if (release != null) {
            out.add(AppSnapshot.parse(release.getSnapshotJson()));
        }
    }

    // ================================================================== 初始化

    /**
     * 手动触发初始化：同步校验并置 RUNNING，真正执行交给独立线程（最长等 10 分钟）。
     * 发起人的 Authorization 只放在局部变量里，由线程闭包持有，不落库。
     */
    public void init(AppDependencyRequest req, String operator, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, req.getAppId(), tenantId);
        PlatformAppDependency row = req.getKey() == null ? null : dependencies.selectByKey(app.getId(), req.getKey());
        if (row == null) {
            throw error("依赖不存在：" + req.getKey());
        }
        if (!MIDDLEWARE.equals(row.getType()) || row.getInstanceId() == null) {
            throw error("只有关联了中间件实例的依赖可以初始化");
        }
        PlatformMiddlewareInstance inst = middleware.get(row.getInstanceId(), app.getTenantId());
        if (!AppInitSupport.supports(inst.getCode())) {
            throw error("该中间件不支持初始化脚本：" + inst.getCode());
        }
        String payload = req.getInitPayload();
        if (payload == null || payload.isBlank()) {
            throw error("请填写初始化内容");
        }
        String status = middleware.statusOf(row.getInstanceId());
        if (!"READY".equals(status)) {
            throw error("实例未就绪（当前状态 " + status + "），就绪后才能初始化");
        }
        if ((row.getInitHash() != null || "SUCCESS".equals(row.getInitStatus()))
                && !Boolean.TRUE.equals(req.getConfirm())) {
            throw error("依赖 " + row.getDepKey() + " 已成功初始化过，再次执行需要确认（confirm=true）");
        }
        String authorization = K8sServerGateway.currentAuthorization();
        if (authorization == null || authorization.isBlank()) {
            throw error("缺少登录凭据，无法发起初始化");
        }
        // 根据应用归属和命名空间解析目标中间件的连接信息。
        ConnInfo info = middlewareInfo(row, app.getTenantId(), app.getId(), app.getNamespace());
        String indexPath = req.getInitPath() == null ? "" : req.getInitPath().trim();
        if ("elasticsearch".equals(inst.getCode()) && !INDEX_PATH.matcher(indexPath).matches()) {
            throw error("Elasticsearch 初始化需要填写目标路径（以 / 开头，例如 /my-index 或 /_index_template/x）");
        }
        // 跨命名空间绑定的凭据先复制到应用命名空间：初始化 Job 里的 secretKeyRef 只能引用同 ns 的 Secret
        ensureMirrorSecrets(app, Set.of(row.getDepKey()));
        // 用目标产品、连接信息和已校验的路径构建执行请求，工作线程复用本次提交内容。
        AppInitRequestDTO dto = buildInitRequest(app, row, inst.getCode(), payload, info, indexPath);
        // 对初始化内容计算摘要，仅在执行成功后写入本次结果。
        String hash = sha256(payload);
        String queued = UUID.randomUUID().toString();
        // 以排队标识申请初始化，未更新到记录时拒绝并发提交。
        if (dependencies.startInit(row.getId(), queued) == 0) {
            throw error("依赖 " + row.getDepKey() + " 正在初始化，请等它结束");
        }
        try {
            // 把当前授权带到工作线程，执行前还要用排队标识认领这一次初始化。
            initExecutor.execute(() -> K8sServerGateway.runAs(authorization,
                    () -> runInit(authorization, row, app, queued, dto, hash)));
        } catch (RejectedExecutionException e) {
            // 线程池拒绝时按原排队标识结束任务，避免该依赖一直显示正在初始化。
            dependencies.finishInit(row.getId(), queued, "FAILED", null, "初始化任务过多，未能提交");
            throw error("当前初始化任务过多，请稍后再试");
        } catch (RuntimeException e) {
            // 提交尚未完成，按原排队标识收尾并继续抛出原异常。技术错误不写入可见记录。
            String message = FailureDiagnostics.businessMessage(e, "请核对任务执行器状态");
            dependencies.finishInit(row.getId(), queued, "FAILED", null, "初始化任务提交失败：" + message);
            throw e;
        }
    }

    /** 核对任务归属后执行依赖初始化。 */
    private void runInit(String authorization, PlatformAppDependency original, PlatformApplication app, String queued, AppInitRequestDTO dto, String hash) {
        Long id = original.getId();
        String attempt = UUID.randomUUID().toString();
        // 以数据库认领结果决定是否继续，未认领到本次初始化任务时不启动执行。
        if (dependencies.claimQueuedInit(id, queued, attempt) == 0) {
            return;
        }
        // 在本次任务的授权范围内复核应用和依赖，退出时释放授权上下文。
        try (AppExecutionAuthorization.Scope ignored = executionAuthorization.open(authorization, app)) {
            // 排队期间同名依赖可能已重建或改绑。执行前重新核对依赖 ID、实例 ID 和应用所在的集群与空间。
            PlatformApplication current = AppGuard.require(apps, app.getId(), app.getTenantId());
            // 用原依赖键重读当前记录，后续同时比对记录 ID 和绑定实例。
            PlatformAppDependency dependency = dependencies.selectByKey(app.getId(), original.getDepKey());
            // 认领后再核对依赖与原始实例，配置变化时不能继续对旧目标执行初始化。
            if (dependency == null || !id.equals(dependency.getId())
                    || !Objects.equals(original.getInstanceId(), dependency.getInstanceId())
                    || !Objects.equals(current.getClusterId(), app.getClusterId())
                    || !Objects.equals(current.getNamespace(), app.getNamespace())) {
                throw error("应用或依赖已变更，请重新确认初始化目标");
            }
            // 只有排队时的目标仍匹配，才向执行面提交初始化请求。
            AppInitResultDTO result = client.init(dto);
            boolean ok = result != null && result.isOk();
            // 按认领标识回写结果，成功才传入内容摘要，日志截断后保存。
            dependencies.finishInit(id, attempt, ok ? "SUCCESS" : "FAILED", ok ? hash : null, cap(initLog(result)));
        } catch (RuntimeException e) {
            log.warn("依赖初始化失败 dep={}", id, FailureDiagnostics.diagnostic(e));
            // 任务可能已在执行面启动。保留已知业务提示，不根据通信异常判断任务未执行。
            String message = FailureDiagnostics.businessMessage(e, "请核对初始化任务状态");
            // 用本次执行标识登记失败，避免覆盖后续重新发起的初始化。
            dependencies.finishInit(id, attempt, "FAILED", null, cap("初始化失败：" + message));
        }
    }

    private static String initLog(AppInitResultDTO result) {
        if (result == null) {
            return "k8s-server 没有返回结果";
        }
        String message = result.getMessage() == null ? "" : result.getMessage();
        String tail = result.getLogTail() == null ? "" : result.getLogTail();
        return tail.isBlank() ? message : message + "\n" + tail;
    }

    /** 组装发送给执行面的依赖初始化请求。 */
    private AppInitRequestDTO buildInitRequest(PlatformApplication app, PlatformAppDependency row, String code,
                                               String payload, ConnInfo info, String indexPath) {
        AppInitRequestDTO dto = new AppInitRequestDTO();
        dto.setClusterId(app.getClusterId());
        dto.setContext(AppExecutionContext.from(app));
        dto.setNamespace(app.getNamespace());
        dto.setJobName(jobName(app.getSlug(), row.getDepKey()));
        dto.setCode(code);
        dto.setPayload(payload);
        if (info == null) {
            return dto;
        }
        dto.setSecretName(info.getSecretName());
        dto.setPasswordKey(info.getPasswordKey());
        Map<String, String> env = new LinkedHashMap<>();
        env.put("HOST", info.getHost());
        if (info.getPort() != null) {
            env.put("PORT", String.valueOf(info.getPort()));
            if ("kafka".equals(code)) {
                env.put("BOOTSTRAP", info.getHost() + ":" + info.getPort());
            }
            if ("elasticsearch".equals(code)) {
                // 协议取自连接信息（实例的 TLS 开关）；缺省按 ES 实例默认开 TLS
                String scheme = info.getExtra() == null ? null : info.getExtra().get("scheme");
                env.put("URL", ("http".equals(scheme) ? "http" : "https") + "://" + info.getHost() + ":"
                        + info.getPort());
                env.put("INDEX_PATH", indexPath);
            }
        }
        dto.setEnv(env);
        if ("mysql".equals(code)) {
            dto.setUsername("root");
        } else if ("postgresql".equals(code)) {
            dto.setUsernameKey(info.getUsernameKey());
        }
        return dto;
    }

    /** Job 名带时间戳避免重试撞名；整体压进 63 位。 */
    static String jobName(String slug, String key) {
        String suffix = "-" + key + "-init-" + Long.toString(System.currentTimeMillis(), 36);
        String base = slug == null ? "app" : slug;
        int room = 63 - suffix.length();
        if (base.length() > room) {
            base = base.substring(0, Math.max(room, 1));
        }
        return (base + suffix).replaceAll("-+$", "");
    }

    /** 副本启动与定时清扫只回收过期尝试，集群脚本可能已执行，需先核实结果。 */
    @EventListener(
            ApplicationReadyEvent.class)
    @Scheduled(fixedDelayString = "${platform.app.init.sweep-interval:5m}")
    public void sweepStaleInit() {
        dependencies.failStaleInit("初始化超时未取得结果，请核实实例状态后决定是否重新执行");
    }

    // ================================================================== 小工具

    private AppOverviewView.DependencyRow view(PlatformAppDependency d) {
        return new AppOverviewView.DependencyRow(d.getDepKey(), d.getType(), d.getOwnership(), d.getInstanceId(),
                statusOf(d), d.getInitStatus(), tail(d.getInitLog()),
                AppSnapshot.scrubExternal(d.getExternalJson()), codeOf(d));
    }

    /** 中间件依赖的实例类型；EXTERNAL、无实例、实例已删或读不到都是 null（概览不能因此失败）。 */
    public String codeOf(PlatformAppDependency dep) {
        if (!MIDDLEWARE.equals(dep.getType()) || dep.getInstanceId() == null || dep.getInstanceId().isBlank()) {
            return null;
        }
        try {
            PlatformMiddlewareInstance inst = instances.selectByPrimaryKey(dep.getInstanceId());
            return inst == null || inst.getDeletedAt() != null ? null : inst.getCode();
        } catch (RuntimeException e) {
            return null;
        }
    }

    static String tail(String log) {
        if (log == null) {
            return null;
        }
        return log.length() <= LOG_VIEW ? log : log.substring(log.length() - LOG_VIEW);
    }

    private static String cap(String log) {
        return log.length() <= LOG_MAX ? log : log.substring(log.length() - LOG_MAX);
    }

    private static String sha256(String text) {
        try {
            byte[] d = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : d) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String str(Object o) {
        return o == null ? "" : String.valueOf(o);
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
