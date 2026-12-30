package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.system.PlatformCredentialMapper;
import com.coding.data.mapper.system.PlatformRegistryProjectMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.system.PlatformCredential;
import com.coding.data.models.system.PlatformRegistryProject;
import com.coding.platformapi.credential.CredentialSecret;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.RegistryProjectView;
import com.coding.platformapi.registry.HarborAdminClient;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.registry.HarborNaming;
import com.coding.platformapi.registry.HarborProjectLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.function.Consumer;

/**
 * Harbor 的租户镜像项目：每租户一个 project + 一个 push/pull robot + 一条租户凭据。
 *
 * <p>装完 Harbor、新建/删除/停用租户时触发；管理员也可手动同步/重建。
 * 幂等：已有可用凭据就跳过，不轮换 robot 口令。
 *
 * <p>管理口令来自集群里的 Secret（{@link SecretService}），只在内存里拼 Basic 头。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class HarborRegistryService {

    static final String COMPONENT = "harbor";
    static final String NAMESPACE = "harbor";
    static final String SECRET_NAME = "platform-harbor-secrets";
    static final String ADMIN_USER = "admin";

    private final PlatformTenantMapper tenants;
    private final PlatformRegistryProjectMapper projects;
    private final PlatformCredentialMapper credentials;
    private final CredentialService credentialService;
    private final K8sComponentClient components;
    private final K8sProvisioningService provisioning;
    /** 「Harbor 装在哪、地址是什么」的唯一真相源 */
    private final HarborInstallLocator harborInstalls;
    private final HarborAdminClient harbor;
    /** robot 轮换后要把新口令铺到各命名空间的拉取凭据上（spec §6.6） */
    private final RegistryPullSecretService pullSecrets;
    private final HarborProjectLock projectLock;

    /**
     * 单个租户项目的同步结果。
     *
     * @param tenantId 租户标识
     * @param tenantName 租户名称
     * @param project 仓库项目
     * @param status 同步状态
     * @param message 同步结果说明
     */
    @Schema(description = "单个租户 Harbor 项目的同步结果")
    public record SyncItem(
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "租户名称") String tenantName,
            @Schema(description = "仓库项目") String project,
            @Schema(description = "同步状态") String status,
            @Schema(description = "同步结果说明") String message) {
    }

    /**
     * 集群仓库同步结果及失败情况。
     *
     * @param clusterId 集群标识
     * @param host 仓库主机地址
     * @param items 逐项同步结果
     * @param failed 失败项数
     */
    @Schema(description = "集群 Harbor 项目的同步明细与失败数量")
    public record SyncResult(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "仓库主机地址") String host,
            @Schema(description = "逐项同步结果") List<SyncItem> items,
            @Schema(description = "失败项数") int failed) {
    }

    /** 该集群上次成功安装 Harbor 的访问地址（**不带 scheme**，镜像路径要用它）；没装/无记录 → null */
    public String harborHost(String clusterId) {
        HarborInstallLocator.Access access = harborAccess(clusterId);
        return access == null ? null : access.host();
    }

    /**
     * 该集群 Harbor 的访问方式（地址 + scheme）；没装/无记录 → null。
     *
     * <p>⚠️ scheme 不能一律拼 {@code http}：Harbor 换成 route / loadBalancer 暴露后走的是 443
     * （TLS 在网关上终结），旧写法会连到一个早就关掉的 nodePort 上 —— 镜像仓库页与流水线推送
     * 都因此失效（2026-10-29 用户撞到）。以安装快照里的 {@code https} 开关为准。
     *
     * <p>解析本身在 {@link HarborInstallLocator} —— 那个类是「Harbor 装在哪」的唯一真相源
     * （{@code CredentialService} 也要用它拒掉指向平台 Harbor 的手工新建）。
     */
    public HarborInstallLocator.Access harborAccess(String clusterId) {
        return harborInstalls.currentAccess(clusterId);
    }

    /** 查询镜像源端点的不可用原因。 */
    public String imageSourceIssue(String host) {
        return harborInstalls.endpointIssue(host, false);
    }

    /** 获取镜像源端点的可用性判定。 */
    public HarborInstallLocator.Gate imageSourceGate(String host) {
        return harborInstalls.endpointGate(host, false);
    }

    /** 平台自己的镜像项目（平台自身构建产物；上游镜像按下面的 {@link #UPSTREAM_PROJECTS} 分） */
    public static final String PLATFORM_PROJECT = "platform";

    /**
     * 上游镜像的项目名 —— **一个上游一个项目**，项目名就是上游主机名。
     *
     * <p>为什么不能都塞进一个 {@code platform} 项目：Harbor 的复制规则只能把镜像放到
     * 「目标项目/源仓库路径」，没法在中间插一段上游主机名。项目按上游分，路径就正好是
     * {@code harbor.ackcp.cloud/quay.io/opstree/redis}，复制规则开箱即用。
     */
    public static final List<String> UPSTREAM_PROJECTS = List.of(
            "docker.io", "quay.io", "ghcr.io", "registry.k8s.io",
            "docker.elastic.co", "registry.istio.io");

    /**
     * 平台在 Harbor 里的**公共项目**（公开读）：自己的 {@code platform} + 各上游主机。
     *
     * <p>镜像仓库页要用它：租户凭据是**项目级** robot，Harbor 的 {@code /projects} 只会回它自己
     * 那一个，而上游镜像全躺在这些公开读的项目里 —— 不补的话页面里看不到它们。
     */
    public static List<String> publicProjectNames() {
        List<String> out = new ArrayList<>();
        out.add(PLATFORM_PROJECT);
        out.addAll(UPSTREAM_PROJECTS);
        return out;
    }

    /**
     * 确保平台自己的项目与各上游项目都存在且**公开读**（匿名可 pull）。
     *
     * <p>这是「镜像来源纳管」的拉取侧前提：公开读之后节点不需要 imagePullSecret；
     * 推送仍走 Harbor 复制规则/管理凭据，不受影响。幂等。
     */
    public void ensurePlatformPublic(String clusterId, String host, boolean https) {
        if (host == null || host.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Harbor 访问域名为空，无法设置公共项目");
        }
        // 首次安装尚无成功记录，升级前的域名或协议也可能已经失效。
        HarborInstallLocator.Access access = new HarborInstallLocator.Access(host, https);
        // 从目标集群的组件 Secret 读取管理员凭据，供本批公共项目操作使用。
        Basic auth = adminOf(clusterId);
        // 用本次安装传入的地址和协议构造访问入口，首次安装无需已有成功记录。
        String baseUrl = access.baseUrl();
        // 取得需开放匿名拉取的项目清单，每个项目独立加锁。
        List<String> projectNames = publicProjectNames();
        for (String project : projectNames) {
            // 只串行化同一集群内同名项目的创建和可见性修改。
            projectLock.withLock(clusterId, project, () -> {
                // 查找或创建目标项目，使用 Harbor 返回的实际项目 ID 设置可见性。
                long projectId = harbor.ensureProject(baseUrl, auth.user(), auth.pass(), project);
                // 远程调用可能跨越锁的有效期，修改可见性前重新核对归属。
                projectLock.requireOwnership(clusterId, project);
                // 在锁仍有效时将该项目设为公开读，供节点匿名拉取镜像。
                harbor.ensurePublicProject(baseUrl, auth.user(), auth.pass(), projectId, project);
                return null;
            });
        }
        log.info("集群 {} 的 Harbor 项目 {} 已确保为公开读", clusterId, projectNames);
    }

    /** 使用本次升级的地址，成功快照此时仍指向旧的入口。 */
    public boolean refreshGcSchedule(String clusterId, String host, boolean https) {
        Basic auth = adminOf(clusterId);
        // 使用本次升级的协议和地址刷新垃圾回收计划，旧入口可能已不可用。
        return harbor.refreshGcSchedule(new HarborInstallLocator.Access(host, https).baseUrl(),
                auth.user(), auth.pass());
    }

    /** 全量同步：平台共享 + 全部启用租户。装完后由组件安装流程调用。 */
    public SyncResult ensureAll(String clusterId) {
        return ensureAll(clusterId, false);
    }

    /**
     * 核对并补齐仓库同步所需的配置。
     *
     * @param clusterId 目标集群标识
     */
    public SyncResult ensureAll(String clusterId, boolean force) {
        // 非安装流程从已登记的入口取得访问参数，再按需强制重建机器人账号。
        return ensureAll(clusterId, requireAccess(clusterId), force);
    }

    /**
     * @param host  Harbor 访问地址。**安装流程必须显式传**：钩子在写 SUCCESS 之前执行，
     *              这时 {@link #harborHost} 还读不到本集群的安装记录（首次安装会永久自锁）。
     * @param force true = 即使凭据存在也删掉 robot 重建。**首次安装（INSTALL）用 true**：
     *              手工卸载后用同一地址重装时，旧凭据看起来仍然可用，但新 Harbor 里没有那个 robot
     *              —— 不强制重建就会一路 skip，流水线 push 全 401。
     *              升级/编辑重放用 false，避免每次改配置都轮换口令。
     */
    public SyncResult ensureAll(String clusterId, String host, boolean https, boolean force) {
        if (host == null || host.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Harbor 访问域名为空：无法同步租户镜像项目");
        }
        return ensureAll(clusterId, new HarborInstallLocator.Access(host, https), force);
    }

    /**
     * 核对并补齐仓库同步所需的配置。
     *
     * @param clusterId 目标集群标识
     */
    private SyncResult ensureAll(String clusterId, HarborInstallLocator.Access access, boolean force) {
        Basic auth = adminOf(clusterId);
        List<SyncItem> items = new ArrayList<>();
        List<PlatformTenant> targets = new ArrayList<>();
        targets.add(null); // 平台共享项目
        targets.addAll(enabledTenants());
        for (PlatformTenant tenant : targets) {
            try {
                items.add(ensureProject(clusterId, tenant, access, auth, force));
            } catch (RuntimeException e) {
                // 线程已收到中断信号，向上层传播失败，不再沿用普通失败的处理路径。
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                // 单项获取锁超时或 Redis 不可用时不能无锁写 ERROR 台账。
                log.warn("Harbor 项目同步未完成，集群 {}", clusterId, FailureDiagnostics.diagnostic(e));
                items.add(new SyncItem(tenant == null ? null : tenant.getId(),
                        tenant == null ? "platform" : tenant.getName(),
                        tenant == null ? PLATFORM_PROJECT : projectOf(tenant), "ERROR",
                        FailureDiagnostics.businessMessage(e, "Harbor 项目同步失败，请核对项目状态")));
            }
        }
        int failed = (int) items.stream().filter(i -> "ERROR".equals(i.status())).count();
        return new SyncResult(clusterId, access.host(), items, failed);
    }

    /** 某个集群上单租户同步（tenantId 为 null = 平台共享） */
    public SyncItem ensureTenant(String clusterId, String tenantId, boolean force) {
        HarborInstallLocator.Access access = requireAccess(clusterId);
        PlatformTenant tenant = tenantId == null ? null : tenants.selectByPrimaryKey(tenantId);
        if (tenantId != null && tenant == null) {
            throw new CloudPlatformException(EnumResponseType.TENANT_NOT_EXIST);
        }
        // 按目标集群取得管理员凭据，租户为空时同步平台共享项目。
        return ensureProject(clusterId, tenant, access, adminOf(clusterId), force);
    }

    /**
     * 重新建立目标项目的仓库关联。
     *
     * @param clusterId 目标集群标识
     * @param tenantId 租户标识
     */
    public SyncItem rebuild(String clusterId, String tenantId) {
        return ensureTenant(clusterId, tenantId, true);
    }

    /** 新建租户时：对每个装过 Harbor 的集群 best-effort 建一次 */
    public void ensureForTenantOnInstalledClusters(String tenantId) {
        PlatformTenant t = tenants.selectByPrimaryKey(tenantId);
        if (t == null) {
            return;
        }
        for (K8sCluster c : provisioning.enabledClusters()) {
            if (harborHost(c.getClusterId()) == null) {
                continue;
            }
            try {
                ensureTenant(c.getClusterId(), tenantId, false);
            } catch (Exception e) {
                log.warn("租户 {} 在集群 {} 的 Harbor 项目同步失败（不阻塞建租户）",
                        tenantId, c.getClusterId(), FailureDiagnostics.diagnostic(e));
            }
        }
    }

    /** 删除租户：回收 robot 与凭据，**保留项目与镜像** */
    public void onTenantDeleted(String tenantId) {
        forEachTenantProject(tenantId, row -> {
            PlatformRegistryProject current = projects.selectById(row.getId());
            if (current != null) {
                deleteTenantProject(current);
            }
        });
        credentials.deleteUnlinkedHarborCredentials(tenantId);
    }

    private void deleteTenantProject(PlatformRegistryProject row) {
        String cluster = row.getClusterId();
        String project = row.getProjectName();
        try {
            // 仅在清理租户机器人时允许使用最近成功记录中保留的历史地址。
            HarborInstallLocator.Access access = harborInstalls.access(cluster);
            if (access != null) {
                Basic auth = adminOf(cluster);
                // 先按远端项目名确认当前项目 ID，项目已不存在时跳过机器人删除。
                Long projectId = harbor.findProjectId(access.baseUrl(), auth.user(), auth.pass(), project);
                if (projectId != null) {
                    // 删除远端账号前复核该集群、项目的锁仍由当前操作持有。
                    projectLock.requireOwnership(cluster, project);
                    // 只删除该项目按平台命名规则生成的机器人，避免按旧 ID 误删其他账号。
                    harbor.deleteRobotByName(access.baseUrl(), auth.user(), auth.pass(), projectId,
                            HarborNaming.robotNameInHarbor(project));
                }
            }
        } catch (Exception e) {
            log.warn("删除租户 {} 的 Harbor 机器人失败", row.getTenantId(), FailureDiagnostics.diagnostic(e));
        }
        // 远端清理失败也会继续清理本地记录，执行前仍须确认项目锁。
        projectLock.requireOwnership(cluster, project);
        // 按租户和集群项目对应的凭据名删除托管连接。
        credentials.deleteManagedProjectCredential(row.getTenantId(), HarborNaming.credentialName(project, cluster));
        // 托管凭据处理完成后，才删除当前项目的关联记录。
        projects.deleteById(row.getId());
    }

    /** 停用/启用租户：凭据开关跟随（停用后流水线选不到） */
    public void onTenantStatusChanged(String tenantId) {
        // 等锁期间可能再次启停；SQL 读取租户当前的启停状态。
        forEachTenantProject(tenantId, row -> credentials.syncManagedProjectStatus(tenantId,
                HarborNaming.credentialName(row.getProjectName(), row.getClusterId())));
        credentials.syncUnlinkedHarborCredentialStatus(tenantId);
    }

    private void forEachTenantProject(String tenantId, Consumer<PlatformRegistryProject> action) {
        for (PlatformRegistryProject row : projects.selectByTenant(tenantId)) {
            try {
                projectLock.withLock(row.getClusterId(), row.getProjectName(), () -> {
                    action.accept(row);
                    return null;
                });
            } catch (RuntimeException e) {
                // 线程已收到中断信号，向上层传播失败，不再沿用普通失败的处理路径。
                if (Thread.currentThread().isInterrupted()) {
                    throw e;
                }
                log.warn("租户 {} 的 Harbor 项目状态同步失败，集群 {}", tenantId,
                        row.getClusterId(), FailureDiagnostics.diagnostic(e));
            }
        }
    }

    /**
     * 查询 Harbor 仓库信息。
     *
     * @param clusterId 目标集群标识
     */
    public List<RegistryProjectView> list(String clusterId) {
        return list(clusterId, null);
    }

    /**
     * @param hatTenantId 租户帽；null = 平台管理员（全量）。租户**只看自己租户那几行** ——
     *                    端点对租户开放后不收窄，等于把别家的项目台账也发下去。
     */
    public List<RegistryProjectView> list(String clusterId, String hatTenantId) {
        return projects.selectByCluster(clusterId).stream()
                .filter(row -> hatTenantId == null || hatTenantId.equals(row.getTenantId()))
                .map(row -> {
            RegistryProjectView v = new RegistryProjectView();
            v.setId(row.getId());
            v.setClusterId(row.getClusterId());
            v.setTenantId(row.getTenantId());
            v.setTenantName(row.getTenantId() == null ? "平台共享"
                    : tenantNameOf(row.getTenantId()));
            v.setHost(row.getHost());
            v.setProjectName(row.getProjectName());
            v.setCredentialId(row.getCredentialId());
            v.setStatus(row.getStatus());
            v.setMessage(row.getMessage());
            v.setLastSyncedAt(row.getLastSyncedAt());
            return v;
        }).toList();
    }

    // ==================== 内部 ====================

    /**
     * 访问 Harbor 使用的用户名和口令。
     *
     * @param user 基本认证用户名
     * @param pass 基本认证密码
     */
    private record Basic(String user, String pass) {
    }

    /** 核对目标项目并在需要时创建。 */
    private SyncItem ensureProject(String clusterId, PlatformTenant tenant, HarborInstallLocator.Access access,
                                   Basic auth, boolean force) {
        String tenantId = tenant == null ? null : tenant.getId();
        String tenantName = tenant == null ? "platform" : tenant.getName();
        String project = tenant == null ? PLATFORM_PROJECT : projectOf(tenant);
        return projectLock.withLock(clusterId, project, () -> {
            PlatformRegistryProject row = projects.selectByClusterAndTenant(clusterId, tenantId);
            boolean firstSync = row == null;
            if (firstSync) {
                // 先登记，租户删除/启停就能找到正在首次同步的项目并使用同一把锁。
                // 唯一键也阻止两个 serviceAccount 归一化为同名项目时覆盖对方的 robot。
                row = newProject(clusterId, tenantId, project, access.host());
                projects.insert(row);
            }
            if (tenantId != null) {
                PlatformTenant current = tenants.selectByPrimaryKey(tenantId);
                if (current == null || !Byte.valueOf((byte) 1).equals(current.getStatus())) {
                    if (firstSync) {
                        projects.deleteById(row.getId());
                    }
                    return new SyncItem(tenantId, tenantName, project, "SKIPPED", "租户已删除或停用");
                }
            }
            return syncLocked(row, tenantName, access, auth, force);
        });
    }

    /** 在项目锁保护下同步 Harbor 项目和机器人凭据。 */
    private SyncItem syncLocked(PlatformRegistryProject row, String tenantName,
                                HarborInstallLocator.Access access, Basic auth, boolean force) {
        String clusterId = row.getClusterId();
        String tenantId = row.getTenantId();
        String project = row.getProjectName();
        String host = access.host();
        String baseUrl = access.baseUrl();
        try {
            // 创建或查找远端项目前先确认仍持有该集群下的项目锁。
            projectLock.requireOwnership(clusterId, project);
            long projectId = harbor.ensureProject(baseUrl, auth.user(), auth.pass(), project);
            // host 变过（Harbor 重装成新地址）也按 force 处理：旧 robot 在新实例里不存在
            boolean hostChanged = !host.equals(row.getHost());
            // ⚠️ 上一次失败（status=ERROR）的行不能 skip：可能旧 robot 已删、凭据行却还在
            if (!force && !hostChanged && "READY".equals(row.getStatus())
                    && row.getCredentialId() != null
                    && credentialMatches(row.getCredentialId(), baseUrl)
                    // 凭据行看着正常也可能**权限不够**（robot 的权限建的时候定死）：
                    // 用 robot 自己的凭据真列一次仓库，失败就当"需要重建"
                    && robotUsable(baseUrl, project, row.getCredentialId())) {
                // 远端验证结束后再次确认锁归属，防止失锁的任务更新同步时间。
                projectLock.requireOwnership(clusterId, project);
                touch(row);
                return new SyncItem(tenantId, tenantName, project, "READY", "已是最新");
            }
            // 旧 robot 先删：Harbor 不返回已存在账号的 secret，只能删后重建。
            // ⚠️ 一律按 project + 名字删，**不用台账里的 robot_id** —— Harbor 重装后 id 会复用，
            // 陈旧 id 可能正好是刚建好的平台/别的租户账号（评审 C/I1）。
            projectLock.requireOwnership(clusterId, project);
            // 使用远端当前项目 ID 和约定的机器人名称定位旧账号。
            harbor.deleteRobotByName(baseUrl, auth.user(), auth.pass(), projectId,
                    HarborNaming.robotNameInHarbor(project));
            // 删除完成后再次检查项目锁，避免失锁时与其他同步任务重复创建账号。
            projectLock.requireOwnership(clusterId, project);
            // 重建项目机器人，使用这次返回的新口令探测仓库权限。
            HarborAdminClient.HarborRobot robot =
                    harbor.createRobot(baseUrl, auth.user(), auth.pass(), project);
            // 用当前入口和新机器人的凭据验证仓库访问权限，探测结果决定同步状态。
            String probeError = harbor.probeRobot(baseUrl, project, robot.name(), robot.secret());
            // 探测结束后确认仍持有项目锁，再保存新凭据。
            projectLock.requireOwnership(clusterId, project);
            // 即使新机器人账号的仓库探测返回错误，也会保存新凭据，并将项目同步状态标记为 ERROR。
            String credentialId = credentialService.upsertManagedRegistry(
                    HarborNaming.credentialName(project, clusterId), baseUrl, tenantId,
                    robot.name(), robot.secret(),
                    "Harbor 自动创建：" + clusterNameOf(clusterId) + " / project " + project);
            String status = probeError == null ? "READY" : "ERROR";
            String message = probeError == null ? "已创建（project " + project + "）"
                    : "robot 已创建，但列不出该 project 的仓库：" + probeError;
            row.setCredentialId(credentialId);
            row.setRobotId(robot.id());
            // 将机器人和凭据的最新关联与探测结果一并写回项目记录。
            updateResult(row, host, status, message);
            // robot 重建 ⇒ 口令变了：各命名空间的 platform-registry-pull 必须跟着换。
            // 不换的后果是拉取 401，而现象和"没配凭据"一模一样 —— 极难查（spec §6.6）。
            if (tenantId != null) {
                // 将新口令下发至租户空间前再次检查项目锁。
                projectLock.requireOwnership(clusterId, project);
                // 同步租户命名空间的镜像拉取凭据，避免继续使用已失效的机器人口令。
                pullSecrets.resyncTenant(clusterId, tenantId);
            }
            return new SyncItem(tenantId, tenantName, project, status,
                    probeError == null ? "已创建" : message);
        } catch (Exception e) {
            // 镜像项目记录和同步响应共用业务提示，机器人凭据及原始响应不能进入台账。
            String message = FailureDiagnostics.businessMessage(e, "Harbor 项目同步失败，请核对项目状态");
            // 项目记录只保留截断后的业务提示，并将本次同步标记为失败。
            updateResult(row, host, "ERROR", truncate(message, 1000));
            // 服务日志单独记录脱敏诊断，不把远端响应附在用户提示中。
            log.warn("集群 {} / 租户 {} 的 Harbor 项目同步失败", clusterId, tenantId, FailureDiagnostics.diagnostic(e));
            return new SyncItem(tenantId, tenantName, project, "ERROR", message);
        }
    }

    /**
     * 凭据行可用**且端点对得上**。
     *
     * <p>端点也要比：早期版本存的是 {@code host:port}（没有 scheme），而 {@code HarborDialect}
     * 对无 scheme 的端点默认补 {@code https://} —— 平台装的 Harbor 只有 HTTP，于是浏览镜像仓库
     * 时报 {@code Unrecognized SSL message, plaintext connection}（2026-10-27 用户撞到）。
     * 对不上就重做一次，把端点修成 {@code http://host:port}。
     */
    private boolean credentialMatches(String credentialId, String endpoint) {
        PlatformCredential c = credentials.selectById(credentialId);
        return c != null && c.getSecretEncrypted() != null && !c.getSecretEncrypted().isBlank()
                && c.getEnabled() != null && c.getEnabled() == 1
                && endpoint.equals(c.getEndpoint());
    }

    /** 用 robot 自己的凭据试一次列仓库；拿不到凭据 / 调用失败都按「需要重建」处理 */
    private boolean robotUsable(String baseUrl, String project, String credentialId) {
        try {
            CredentialSecret s = credentialService.resolveSecret(credentialId);
            if (s == null || s.getSecret() == null) {
                return false;
            }
            return harbor.probeRobot(baseUrl, project, s.getUsername(), s.getSecret()) == null;
        } catch (Exception e) {
            log.warn("校验 Harbor robot 能否列仓库时出错，按需要重建处理", FailureDiagnostics.diagnostic(e));
            return false;
        }
    }

    private void touch(PlatformRegistryProject row) {
        row.setStatus("READY");
        row.setMessage("已是最新");
        row.setLastSyncedAt(new Date());
        row.setUpdatedAt(new Date());
        projects.updateResult(row);
    }

    private static PlatformRegistryProject newProject(String clusterId, String tenantId, String project, String host) {
        PlatformRegistryProject row = new PlatformRegistryProject();
        Date now = new Date();
        row.setId(ULIDGenerator.generateULID());
        row.setClusterId(clusterId);
        row.setTenantId(tenantId);
        row.setProjectName(project);
        row.setHost(host);
        row.setStatus("SYNCING");
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        return row;
    }

    private void updateResult(PlatformRegistryProject row, String host, String status, String message) {
        // 成功和失败都经过此处，失去项目锁的任务不能覆盖项目同步结果。
        projectLock.requireOwnership(row.getClusterId(), row.getProjectName());
        Date now = new Date();
        row.setHost(host);
        row.setStatus(status);
        row.setMessage(message);
        row.setLastSyncedAt(now);
        row.setUpdatedAt(now);
        projects.updateResult(row);
    }

    private HarborInstallLocator.Access requireAccess(String clusterId) {
        String issue = harborInstalls.unavailableReason(clusterId);
        if (issue != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, issue);
        }
        HarborInstallLocator.Access access = harborAccess(clusterId);
        if (access == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该集群没有可用的 Harbor 安装记录（请先安装 Harbor 组件）");
        }
        return access;
    }

    /**
     * Harbor 管理账号的 Basic 头。口令由 k8s-server 生成、只存在集群的 Secret 里，
     * 这里经 PLATFORM 端点读回来（组件命名空间不在租户分配表里，通用 /secrets 读不到）。
     */
    private Basic adminOf(String clusterId) {
        String pass = components.harborAdminPassword(clusterId, NAMESPACE, SECRET_NAME);
        if (pass == null || pass.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Harbor 管理口令 Secret 不可用：" + NAMESPACE + "/" + SECRET_NAME);
        }
        return new Basic(ADMIN_USER, pass);
    }

    private static String projectOf(PlatformTenant t) {
        return HarborNaming.projectName(t.getServiceAccount());
    }

    private List<PlatformTenant> enabledTenants() {
        return tenants.listAll().stream()
                .filter(t -> t.getStatus() != null && t.getStatus() == 1)
                .toList();
    }

    private String tenantNameOf(String tenantId) {
        PlatformTenant t = tenants.selectByPrimaryKey(tenantId);
        return t == null ? tenantId : t.getName();
    }

    private String clusterNameOf(String clusterId) {
        for (K8sCluster c : provisioning.enabledClusters()) {
            if (clusterId.equals(c.getClusterId())) {
                return c.getClusterName();
            }
        }
        return clusterId;
    }

    private static String truncate(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
