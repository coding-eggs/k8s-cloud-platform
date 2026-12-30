package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.GatewayListenerRules;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.HarborInstallRequest;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.HarborRegistryService;
import com.coding.platformapi.services.StorageClassService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;

import static com.coding.platformapi.components.install.HarborValues.HARBOR_EXTERNAL_DB_SECRET;
import static com.coding.platformapi.components.install.HarborValues.HARBOR_EXTERNAL_REDIS_SECRET;
import static com.coding.platformapi.components.install.HarborValues.HARBOR_HTTPS_LISTENER;
import static com.coding.platformapi.components.install.HarborValues.HARBOR_TLS_SECRET;
import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;
import static com.coding.platformapi.components.install.InstallSupport.isBlank;
import static com.coding.platformapi.components.install.InstallSupport.joinNotes;
import static com.coding.platformapi.components.install.InstallSupport.putPath;
import static com.coding.platformapi.components.install.InstallSupport.readPath;

/** 处理 Harbor 访问方式、数据源迁移和凭据，安装成功后同步网关、租户及垃圾回收计划。 */
@Component("harbor")
@Slf4j
public final class HarborInstallHandler implements ComponentInstallHandler {

    /** 默认 HTTPS 端口 */
    private static final int DEFAULT_HARBOR_HTTPS_PORT = 443;
    private static final int DEFAULT_HARBOR_HTTPS_NODE_PORT = 30443;
    private static final Set<String> HARBOR_MODES =
            Set.of("route", "loadBalancer", "nodePort");
    private static final int DEFAULT_HARBOR_NODE_PORT = 30002;
    private static final int DEFAULT_HARBOR_PORT = 80;
    private static final int DEFAULT_HARBOR_DB_PORT = 5432;
    private static final String DEFAULT_HARBOR_DB_NAME = "registry";
    private static final String DEFAULT_HARBOR_DB_SSLMODE = "disable";
    private static final Set<String> HARBOR_DB_SSL_MODES =
            Set.of("disable", "require", "verify-ca", "verify-full");
    /** 外部 Redis 单实例地址 host:port（sentinel 列表暂不支持） */
    private static final Pattern HARBOR_REDIS_ADDR =
            Pattern.compile("^[a-z0-9]([a-z0-9.-]*[a-z0-9])?:[0-9]{1,5}$");

    /** 访问地址：不带 scheme/path/端口（端口在各自的独立字段里），全小写 */
    private static final Pattern HARBOR_HOST =
            Pattern.compile("^[a-z0-9]([a-z0-9.-]*[a-z0-9])?$");

    private static final Pattern IPV4 =
            Pattern.compile("^\\d{1,3}(\\.\\d{1,3}){3}$");

    private final ClusterComponentService components;
    private final StorageClassService storageClasses;
    private final K8sClient k8s;
    private final K8sComponentClient client;
    private final HarborRegistryService harborRegistry;
    private final String harborDefaultHost;
    private final String harborTlsCertFile;
    private final String harborTlsKeyFile;

    /** 平台默认域名和证书位置只用于补齐表单留空的配置。 */
    public HarborInstallHandler(ClusterComponentService components, StorageClassService storageClasses, K8sClient k8s,
                                K8sComponentClient client, HarborRegistryService harborRegistry,
                                @Value("${platform.harbor.default-host:harbor.ackcp.cloud}") String harborDefaultHost,
                                @Value("${platform.harbor.tls-cert-file:}") String harborTlsCertFile,
                                @Value("${platform.harbor.tls-key-file:}") String harborTlsKeyFile) {
        this.components = components;
        this.storageClasses = storageClasses;
        this.k8s = k8s;
        this.client = client;
        this.harborRegistry = harborRegistry;
        this.harborDefaultHost = harborDefaultHost;
        this.harborTlsCertFile = harborTlsCertFile;
        this.harborTlsKeyFile = harborTlsKeyFile;
    }

    @Override
    public Prepared prepareInputs(InstallForm form) {
        Map<String, Object> previous = form.history().platformInputs();
        if (!form.recipe().harborRegistry()) {
            return Prepared.NONE;
        }
        // 合并本次表单和历史配置，再用平台配置补齐缺失的域名和 HTTPS 证书。
        HarborInstallRequest harbor = resolveHarbor(form.request().getHarbor(), previous.get("harbor"));
        // 按暴露方式检查访问地址和端口，路由模式只接受不带端口的域名。
        requireHarbor(harbor);
        // 按安装或编辑场景检查数据库、Redis 的来源和外部连接信息。
        requireHarborSource(harbor, previous, form.action());
        if ("route".equals(harbor.getExposeMode())) {
            // 路由模式需要 Istio 网关具备承载 Harbor 入口的能力。
            requireHarborRouteDependency(form.request().getClusterId());
        }
        // 新装直连仓库无需访问 Istio。已有安装即使上一次清理失败，重试也要再次核对实际监听。
        boolean reconcile = form.history().baseline() != null || form.action() != ComponentAction.INSTALL;
        return new HarborInstall(form.request().getClusterId(), harbor, harborListeners(harbor), reconcile);
    }

    /** 口令和证书只保存在本次安装表单，写入快照时逐项挑选允许回填的字段。 */
    @RequiredArgsConstructor
    private final class HarborInstall implements Prepared {
        private final String clusterId;
        private final HarborInstallRequest harbor;
        private final List<GatewayListenerDTO> listeners;
        private final boolean reconcile;

        @Override
        public void configureSpec(ReleaseInstallSpecDTO spec) {
            if ("harbor".equals(spec.getChartCode()) && !listeners.isEmpty()) {
                // 仅 HTTPS 路由依赖 443 监听，切走时允许先完成 Helm 再清理旧监听。
                spec.setGatewayListeners(listeners);
            }
        }

        @Override
        public List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
            // 暴露方式、数据源及代理配置会决定哪些子组件需要 PVC。
            List<ReleaseSpec> releases = HarborValues.applyHarborValues(merged, harbor);
            // 复用遗留 PVC 的存储类，只有新卷需要检查动态供应能力。
            alignHarborStorageClasses(clusterId, harbor, releases);
            return releases;
        }

        @Override
        public boolean storageChecked() {
            // 当前启用的 PVC 已单独核对，不能重复校验已停用的内置数据库等存储项。
            return true;
        }

        @Override
        public List<ReleaseSpec> executionReleases(List<ReleaseSpec> releases) {
            // 暂停迁移只将本次下发的应用副本调为零，恢复所需的参数留在快照中。
            return Boolean.TRUE.equals(harbor.getMigrationPaused())
                    ? HarborValues.pauseHarborApplications(releases) : releases;
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            // 仅保存重试字段，证书、私钥及数据库和 Redis 口令不进入操作记录。
            HarborValues.writeSnapshot(harbor, platform);
        }

        @Override
        public void beforeInstall(List<ReleaseSpec> releases) {
            // 根据 TLS 终止位置选择 Harbor 或网关命名空间。
            prepareHarborTlsSecret(clusterId, harbor);
            // 管理员口令和内部密钥由执行面生成，已存在时沿用。
            client.applyHarborSecrets(clusterId, "harbor", "platform-harbor-secrets");
            // 外部 PostgreSQL 和 Redis 的凭据必须在 Chart 渲染前就绪。
            prepareHarborExternalSecrets(clusterId, harbor);
        }

        @Override
        public String afterInstall(InstallTask task) {
            // 路由模式的 HTTPS 监听独立于 Harbor Core，暂停迁移时仍需合并。
            String gatewayNote = reconcile || !listeners.isEmpty() ? configureHarborGateway(task, listeners) : null;
            if (Boolean.TRUE.equals(harbor.getMigrationPaused())) {
                return gatewayNote;
            }
            // 成功记录尚未保存，公共项目和租户同步都使用本次安装入口。
            String publicNote = ensureHarborPlatformPublic(task, harbor);
            // 用本次地址同步租户，重新安装时重建机器人账号。
            String tenantNote = syncHarborTenants(task, harbor);
            // 租户同步失败时也要继续尝试刷新升级后的垃圾回收计划。
            String gcNote = refreshHarborGcSchedule(task, harbor);
            // 保留网关和垃圾回收提示的优先顺序，随后展示两类项目同步结果。
            String projectNote = joinNotes(publicNote, tenantNote);
            // 先合并垃圾回收和项目同步提示，最终把网关提示排在最前。
            return joinNotes(gatewayNote, joinNotes(gcNote, projectNote));
        }
    }

    /** Harbor 暴露方式和端口优先取表单值，其次取历史快照，最后取默认值。 */
    @SuppressWarnings("unchecked")
    private HarborInstallRequest resolveHarbor(HarborInstallRequest requested, Object previous) {
        Map<String, Object> prev = previous instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        String mode = firstNonBlank(requested == null ? null : requested.getExposeMode(),
                asString(prev.get("exposeMode")), "nodePort");
        String host = firstNonBlank(requested == null ? null : requested.getHost(),
                asString(prev.get("host")));
        Integer nodePort = firstNonNullInt(requested == null ? null : requested.getNodePort(),
                prev.get("nodePort"), DEFAULT_HARBOR_NODE_PORT);
        Integer port = firstNonNullInt(requested == null ? null : requested.getPort(),
                prev.get("port"), DEFAULT_HARBOR_PORT);

        HarborInstallRequest out = new HarborInstallRequest(mode,
                host == null ? null : host.trim(), nodePort, port);
        // 来源只能来自表单/上次快照；口令**只**来自本次请求（快照里不存）
        out.setDatabaseMode(firstNonBlank(requested == null ? null : requested.getDatabaseMode(),
                asString(prev.get("databaseMode")), "internal"));
        out.setDbHost(firstNonBlank(requested == null ? null : requested.getDbHost(),
                asString(prev.get("dbHost"))));
        out.setDbPort(firstNonNullInt(requested == null ? null : requested.getDbPort(),
                prev.get("dbPort"), DEFAULT_HARBOR_DB_PORT));
        out.setDbUsername(firstNonBlank(requested == null ? null : requested.getDbUsername(),
                asString(prev.get("dbUsername"))));
        out.setDbName(firstNonBlank(requested == null ? null : requested.getDbName(),
                asString(prev.get("dbName")), DEFAULT_HARBOR_DB_NAME));
        out.setDbSslMode(firstNonBlank(requested == null ? null : requested.getDbSslMode(),
                asString(prev.get("dbSslMode")), DEFAULT_HARBOR_DB_SSLMODE));
        out.setDbPassword(requested == null ? null : requested.getDbPassword());
        out.setRedisMode(firstNonBlank(requested == null ? null : requested.getRedisMode(),
                asString(prev.get("redisMode")), "internal"));
        out.setRedisAddr(firstNonBlank(requested == null ? null : requested.getRedisAddr(),
                asString(prev.get("redisAddr"))));
        out.setRedisUsername(firstNonBlank(requested == null ? null : requested.getRedisUsername(),
                asString(prev.get("redisUsername"))));
        out.setRedisPassword(requested == null ? null : requested.getRedisPassword());
        // 未提交迁移开关时沿用上次的暂停状态，恢复应用需显式提交 false。
        out.setMigrationPaused(requested != null && requested.getMigrationPaused() != null
                ? requested.getMigrationPaused() : Boolean.TRUE.equals(prev.get("migrationPaused")));
        // HTTPS 开关可从快照回填，证书和私钥取自本次请求或平台配置的文件。
        boolean https = requested != null && requested.getHttps() != null
                ? requested.getHttps()
                : Boolean.TRUE.equals(prev.get("https"));
        out.setHttps(https);
        out.setHttpsPort(firstNonNullInt(requested == null ? null : requested.getHttpsPort(),
                prev.get("httpsPort"), DEFAULT_HARBOR_HTTPS_PORT));
        out.setHttpsNodePort(firstNonNullInt(requested == null ? null : requested.getHttpsNodePort(),
                prev.get("httpsNodePort"), DEFAULT_HARBOR_HTTPS_NODE_PORT));
        out.setTlsCert(requested == null ? null : requested.getTlsCert());
        out.setTlsKey(requested == null ? null : requested.getTlsKey());
        // 按字段区分省略和显式清空。单独修改端口不能丢失原先分别设置的两套代理。
        String http = requested == null ? null : requested.getHttpProxy();
        String httpsProxy = requested == null ? null : requested.getHttpsProxy();
        String bypass = requested == null ? null : requested.getNoProxy();
        out.setHttpProxy(http == null ? asString(prev.get("httpProxy")) : http);
        out.setHttpsProxy(httpsProxy == null ? asString(prev.get("httpsProxy")) : httpsProxy);
        out.setNoProxy(bypass == null ? asString(prev.get("noProxy")) : bypass);
        // 对合并后的代理地址检查凭据、查询参数和片段，历史值也要通过校验。
        InstallSupport.requireSafeAddress("Harbor HTTP 代理", out.getHttpProxy());
        InstallSupport.requireSafeAddress("Harbor HTTPS 代理", out.getHttpsProxy());
        // 免代理列表也先校验，两个代理都为空时再清空列表。
        InstallSupport.requireSafeAddress("Harbor 免代理", out.getNoProxy());
        if (isBlank(out.getHttpProxy()) && isBlank(out.getHttpsProxy())) {
            out.setNoProxy("");
        }
        // 先用平台配置补齐缺失的域名和 HTTPS 证书，再校验最终使用的域名。
        applyHarborDefaults(out);
        if (https) {
            // 平台启用 Harbor HTTPS 时要求填写域名，拒绝空地址和 IPv4 地址。
            if (isBlank(out.getHost()) || isIpAddress(out.getHost())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "Harbor 开 HTTPS 必须用域名（证书只对域名有效），当前是：" + out.getHost());
            }
        }
        return out;
    }

    /**
     * 表单留空的项用配置补齐：域名取 {@code platform.harbor.default-host}，
     * HTTPS 证书取 {@code platform.harbor.tls-cert-file} / {@code tls-key-file}。
     *
     * <p>为什么要有它：域名与证书在生产里是固定的，每次都让人重新粘 PEM 既啰嗦又容易贴错。
     * 都没配时保持原样 —— 「留空 = 沿用集群里已有的 harbor-tls」这条仍然有效。
     */
    public void applyHarborDefaults(HarborInstallRequest out) {
        if (out == null) {
            return;
        }
        if (isBlank(out.getHost())) {
            out.setHost(harborDefaultHost);
        }
        // 仅在需要补齐证书时读取平台证书文件及配套的私钥文件。
        if (Boolean.TRUE.equals(out.getHttps()) && isBlank(out.getTlsCert())
                && !isBlank(harborTlsCertFile)) {
            // 仅在本次表单没有证书且平台指定证书文件时读取证书。
            out.setTlsCert(readCertificateFile(harborTlsCertFile, "Harbor 证书"));
            if (!isBlank(harborTlsKeyFile)) {
                // 私钥单独配置，未指定文件时保留表单中的值。
                out.setTlsKey(readCertificateFile(harborTlsKeyFile, "Harbor 私钥"));
            }
        }
    }

    /** Helm 执行前区分证书和私钥读取失败，内部文件路径不进入错误提示。 */
    private static String readCertificateFile(String path, String what) {
        try {
            return Files.readString(Path.of(path.trim()));
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    what + "文件读不到，请检查文件配置和读取权限", e);
        }
    }

    /** 简易 IPv4 判断（HTTPS 只能用域名，用 IP 时直接拒） */
    static boolean isIpAddress(String host) {
        return host != null && host.matches("^\\d{1,3}(\\.\\d{1,3}){3}$");
    }

    private static Integer firstNonNullInt(Integer requested, Object previous, int fallback) {
        if (requested != null) {
            return requested;
        }
        if (previous instanceof Number n) {
            return n.intValue();
        }
        if (previous instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    /**
     * Harbor 暴露方式与访问地址必填，且按模式校验。
     *
     * <p>route 模式的 host 会写进 HTTPRoute 的 hostnames —— Gateway API 明确**不允许 IP**，
     * 也不接受端口；IP 直连必须选 loadBalancer / nodePort。
     */
    private static void requireHarbor(HarborInstallRequest harbor) {
        String mode = harbor == null ? null : harbor.getExposeMode();
        if (mode == null || !HARBOR_MODES.contains(mode)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的 Harbor 暴露方式：" + mode + "（可选 route / loadBalancer / nodePort）");
        }
        String host = harbor.getHost();
        if ("route".equals(mode) && host != null && host.contains(":")) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "route 模式的域名不能带端口（端口由 external-gateway 的 listener 决定）");
        }
        if ("route".equals(mode) && host != null && IPV4.matcher(host.trim()).matches()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "route 模式必须用域名（Gateway API 不允许 IP；IP 直连请选 loadBalancer / nodePort）");
        }
        if (host == null || host.isBlank() || !HARBOR_HOST.matcher(host.trim()).matches()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请填写 Harbor 访问地址（IP 或域名，不带 http:// 与路径）");
        }
        if ("nodePort".equals(mode)) {
            Integer nodePort = harbor.getNodePort();
            if (nodePort == null || nodePort < 1 || nodePort > 65535) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "NodePort 必须在 1~65535 之间（默认 30002）");
            }
        }
        if ("loadBalancer".equals(mode)) {
            Integer port = harbor.getPort();
            if (port == null || port < 1 || port > 65535) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "Service 端口必须在 1~65535 之间（默认 80）");
            }
        }
    }

    /**
     * 数据库 / Redis 来源与外部连接信息。
     *
     * <p>禁止通过升级直接从内置服务切到外部服务。切回内置服务时，
     * 上一次保存和本次提交都要保持应用暂停，以便迁移数据。
     *
     * <p>口令：首次安装必填；编辑时留空 = 沿用已有 Secret（由 k8s-server 校验 Secret 是否存在）。
     */
    @SuppressWarnings("unchecked")
    private static void requireHarborSource(HarborInstallRequest h, Map<String, Object> previousPlatform,
                                            ComponentAction action) {
        String dbMode = h.getDatabaseMode();
        String redisMode = h.getRedisMode();
        if (!"internal".equals(dbMode) && !"external".equals(dbMode)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的 Harbor 数据库来源：" + dbMode + "（internal / external）");
        }
        if (!"internal".equals(redisMode) && !"external".equals(redisMode)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的 Harbor Redis 来源：" + redisMode + "（internal / external）");
        }
        boolean install = action == ComponentAction.INSTALL;
        boolean paused = Boolean.TRUE.equals(h.getMigrationPaused());
        if (install && paused) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请通过编辑已安装的 Harbor 暂停应用");
        }
        if (!install && previousPlatform.get("harbor") instanceof Map<?, ?> prev) {
            // 从外部服务切回内置服务时，上次保存和本次提交都必须处于暂停状态。
            boolean staysPaused = paused && Boolean.TRUE.equals(prev.get("migrationPaused"));
            // 先校验数据库来源，未持续暂停时禁止直接切换。
            requireHarborSourceChange("数据库", asString(prev.get("databaseMode")), dbMode, staysPaused);
            // Redis 使用相同的迁移暂停条件，但独立比较数据源。
            requireHarborSourceChange("Redis", asString(prev.get("redisMode")), redisMode, staysPaused);
        }
        if ("external".equals(dbMode)) {
            if (h.getDbHost() == null || h.getDbHost().isBlank()
                    || !HARBOR_HOST.matcher(h.getDbHost()).matches()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "请填写外部数据库地址（IP 或域名，不带 http:// 与端口；端口单独填）");
            }
            if (h.getDbPort() == null || h.getDbPort() < 1 || h.getDbPort() > 65535) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "外部数据库端口必须在 1~65535 之间（默认 5432）");
            }
            if (h.getDbUsername() == null || h.getDbUsername().isBlank()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "请填写外部数据库用户名");
            }
            if (h.getDbName() == null || h.getDbName().isBlank()) {
                h.setDbName(DEFAULT_HARBOR_DB_NAME);
            }
            if (!HARBOR_DB_SSL_MODES.contains(h.getDbSslMode())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "外部数据库 sslmode 只能是 disable / require / verify-ca / verify-full");
            }
            if (install && (h.getDbPassword() == null || h.getDbPassword().isBlank())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "请填写外部数据库口令（首次安装必须填；编辑时留空 = 不改）");
            }
        }
        if ("external".equals(redisMode)) {
            if (h.getRedisAddr() == null || h.getRedisAddr().isBlank()
                    || !HARBOR_REDIS_ADDR.matcher(h.getRedisAddr().trim()).matches()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "外部 Redis 地址应形如 redis.internal:6379（sentinel 列表暂不支持）");
            }
            if (install && (h.getRedisPassword() == null || h.getRedisPassword().isBlank())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "请填写外部 Redis 口令（首次安装必须填；编辑时留空 = 不改）");
            }
        }
    }

    private static void requireHarborSourceChange(String label, String previous, String requested,
                                                   boolean staysPaused) {
        if (previous == null || previous.equals(requested)) {
            return;
        }
        if (!"internal".equals(requested)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "外部" + label + "只能在首次安装时选择");
        }
        if (!staysPaused) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "切换到内置" + label + "前，请先保存「暂停应用以迁移数据」，切换期间保持暂停");
        }
    }

    /** route 模式必须已有健康的 istio（external-gateway）；另两种模式不要求 */
    private void requireHarborRouteDependency(String clusterId) {
        ComponentStatusDTO istio = components.status(clusterId).stream().filter(row -> "istio".equals(row.getCode()))
                .findFirst().orElse(null);
        // 除了 Istio 运行状态，还要核对 Harbor 路由依赖的 external-gateway 是否可用。
        String reason = ClusterComponentService.reasonOf(istio, "Istio", ClusterComponentService.HARBOR_ROUTE);
        if (reason != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "无法使用 route 模式：" + reason + "。也可改用 loadBalancer 或 nodePort");
        }
    }

    /**
     * 把 Harbor 的存储类对齐到集群上**已经存在的盘**。
     *
     * <p>为什么必须对齐：chart 给 PVC 打了 {@code helm.sh/resource-policy: keep}，上次安装失败
     * （helm 回滚 = uninstall）后盘会留下。PVC 的 {@code storageClassName} 创建后不可变，而表单
     * 留空 = 跟随集群默认 = manifest 里没有这个字段 —— helm 4 的 SSA 会把它抹成 null，直接
     * {@code Forbidden: spec is immutable after creation}（2026-10-27 真集群上就是这么失败的）。
     *
     * <p>规则：表单留空 → 填回盘上的存储类（复用旧盘，重试就能装成）；表单显式选了别的 →
     * 直接拒绝。读取 PVC 失败时跳过对齐，后续按新卷校验存储类。
     */
    private void alignHarborStorageClasses(String clusterId, HarborInstallRequest harbor,
                                           List<ReleaseSpec> releases) {
        ReleaseSpec target = releases.stream()
                .filter(r -> "platform-harbor".equals(r.releaseName())).findFirst().orElse(null);
        if (target == null) {
            return;
        }
        // 到目标 release 所在的命名空间查找可复用的 PVC 及其存储类。
        Map<String, String> bound = existingStorageClasses(clusterId, target.namespace());
        LinkedHashSet<String> newVolumes = new LinkedHashSet<String>();
        Map<String, Object> values = target.contractValues();
        // 只检查本次启用的服务所需的卷，排除外部数据库、外部 Redis 和已停用的 Trivy。
        for (Map.Entry<String, String> e : harborPvcKeys(harbor, values).entrySet()) {
            String existing = bound.get(e.getValue());
            Object requested = readPath(values, e.getKey());
            String wanted = requested instanceof String s ? s.trim() : "";
            // 查不到 PVC 记录时按新卷校验存储类。查到记录但存储类为空时跳过对齐。
            if (existing == null) {
                newVolumes.add(wanted);
                continue;
            }
            if (existing.isBlank()) {
                continue;
            }
            if (wanted.isEmpty()) {
                // 用户未指定存储类时沿用已绑定 PVC 的值，避免提交不可变字段的修改。
                putPath(values, e.getKey(), existing);
                log.info("Harbor 复用遗留 PVC {}：存储类按盘上的 {} 填回", e.getValue(), existing);
            } else if (!wanted.equals(existing)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "命名空间 " + target.namespace() + " 已存在 PVC " + e.getValue()
                                + "（存储类 " + existing + "）—— 上次安装失败后保留下来的。"
                                + "PVC 的存储类创建后不可改：把存储类填成 " + existing
                                + " 复用这块盘，或先在集群侧删掉这个 PVC 再装");
            }
        }
        if (!newVolumes.isEmpty()) {
            // 仅新卷需要检查存储类的动态供应能力，复用已有卷时跳过。
            storageClasses.requireProvisioning(clusterId, newVolumes, "配置 Harbor 存储");
        }
    }

    /**
     * 字段路径 → chart 渲染出来的 PVC 名（{@code fullnameOverride=harbor} 是契约）。
     * 只列这次真的会创建的盘：外部库 / 关掉 Trivy 时对应的 PVC 不渲染。
     */
    private static Map<String, String> harborPvcKeys(HarborInstallRequest harbor,
                                                     Map<String, Object> values) {
        Map<String, String> keys = new LinkedHashMap<>();
        keys.put("persistence.persistentVolumeClaim.registry.storageClass", "harbor-registry");
        keys.put("persistence.persistentVolumeClaim.jobservice.jobLog.storageClass", "harbor-jobservice");
        if (!"external".equals(harbor.getDatabaseMode())) {
            keys.put("persistence.persistentVolumeClaim.database.storageClass",
                    "database-data-harbor-database-0");
        }
        if (!"external".equals(harbor.getRedisMode())) {
            keys.put("persistence.persistentVolumeClaim.redis.storageClass", "data-harbor-redis-0");
        }
        if (Boolean.TRUE.equals(readPath(values, "trivy.enabled"))) {
            keys.put("persistence.persistentVolumeClaim.trivy.storageClass", "data-harbor-trivy-0");
        }
        return keys;
    }

    /** 命名空间里已存在的 PVC → 存储类。读失败当作「没有」并留日志：不能因为对齐失败挡住安装 */
    private Map<String, String> existingStorageClasses(String clusterId, String namespace) {
        PersistentVolumeClaimDTO query = new PersistentVolumeClaimDTO();
        query.setClusterId(clusterId);
        query.setNamespace(namespace);
        try {
            // 按本次发布的命名空间查找现有卷，避免套用其他命名空间的同名 PVC。
            List<PersistentVolumeClaimDTO> list = k8s.list(query);
            // 查询或解析异常均按未取得存量卷处理，后续仍检查新卷供应能力。
            return storageClassesByClaim(list);
        } catch (Exception ex) {
            log.warn("读取 PVC 失败，跳过 Harbor 存储类对齐", FailureDiagnostics.diagnostic(ex));
            return Map.of();
        }
    }

    /** 保留存储类为空的 PVC，区别于未查询到同名卷。 */
    private static Map<String, String> storageClassesByClaim(List<PersistentVolumeClaimDTO> list) {
        Map<String, String> out = new LinkedHashMap<>();
        for (PersistentVolumeClaimDTO pvc : list == null ? List.<PersistentVolumeClaimDTO>of() : list) {
            if (pvc.getName() != null) {
                out.put(pvc.getName(), Objects.toString(pvc.getStorageClassName(), ""));
            }
        }
        return out;
    }

    /** HTTPS 证书留空时继续使用集群中的 Secret，避免编辑时重复导入。 */
    private void prepareHarborTlsSecret(String clusterId, HarborInstallRequest harbor) {
        if (!Boolean.TRUE.equals(harbor.getHttps()) || isBlank(harbor.getTlsCert())) {
            return;
        }
        // 路由模式在 Istio 网关终止 TLS，直连模式由 Harbor 自己读取证书。
        String namespace = "route".equals(harbor.getExposeMode()) ? "istio-system" : "harbor";
        // 将本次证书和私钥写入 TLS 终止端，监听器和 Chart 只引用固定名称。
        client.applyTlsSecret(clusterId, namespace, HARBOR_TLS_SECRET,
                harbor.getTlsCert(), harbor.getTlsKey());
    }

    /** 数据库与 Redis 可独立选择外部服务，内置服务不传入对应的外部凭据。 */
    private void prepareHarborExternalSecrets(String clusterId, HarborInstallRequest harbor) {
        boolean dbExternal = "external".equals(harbor.getDatabaseMode());
        boolean redisExternal = "external".equals(harbor.getRedisMode());
        if (dbExternal || redisExternal) {
            // Redis 的 Chart 模板会在渲染时读取 Secret，必须先写好外部连接凭据。
            client.applyHarborExternalSecrets(clusterId, "harbor",
                    dbExternal, HARBOR_EXTERNAL_DB_SECRET, dbExternal ? harbor.getDbPassword() : null,
                    redisExternal, HARBOR_EXTERNAL_REDIS_SECRET,
                    redisExternal ? harbor.getRedisUsername() : null,
                    redisExternal ? harbor.getRedisPassword() : null);
        }
    }

    /** 只有路由模式下的 HTTPS 在 Istio 终止，其他方式不占用共享入口上的保留名称。 */
    private static List<GatewayListenerDTO> harborListeners(HarborInstallRequest harbor) {
        if (!Boolean.TRUE.equals(harbor.getHttps()) || !"route".equals(harbor.getExposeMode())) {
            return List.of();
        }
        GatewayListenerDTO listener = new GatewayListenerDTO();
        listener.setName(HARBOR_HTTPS_LISTENER);
        listener.setPort(DEFAULT_HARBOR_HTTPS_PORT);
        listener.setProtocol("HTTPS");
        listener.setTlsMode("Terminate");
        listener.setTlsSecret(HARBOR_TLS_SECRET);
        listener.setHostname(harbor.getHost());
        List<GatewayListenerDTO> listeners = List.of(listener);
        GatewayListenerRules.validate(listeners, true);
        return listeners;
    }

    /** 合并或清理 Harbor 的监听。失败只追加固定提示，避免执行面原始响应进入操作记录。 */
    private String configureHarborGateway(InstallTask task, List<GatewayListenerDTO> listeners) {
        try {
            // 退出 HTTPS 路由时只回收 Harbor 监听，证书、应用授权和 Istio 端口表仍保留。
            if (listeners.isEmpty()) {
                return client.clearExternalGatewayListeners(task.clusterId(), task.componentCode())
                        ? null : "Harbor 旧监听未清理，请检查 external-gateway 后重试";
            }
            return client.ensureExternalGateway(task.clusterId(), "istio-system", "external-gateway",
                    "external-gateway", listeners, true) ? null : "Gateway API CRD 未就绪，443 listener 未下发";

        } catch (RuntimeException failure) {
            log.warn("组件 {} 同步 Harbor 网关失败，异常类型 {}", task.id(), failure.getClass().getSimpleName());
            return listeners.isEmpty() ? "Harbor 旧监听未清理，请检查 external-gateway 后重试"
                    : "Harbor 网关写入失败，请检查 443 监听和入口 Service 后重试";
        }
    }

    /** 节点匿名拉取需要平台项目公开可读，设置失败时仍继续同步租户项目。 */
    private String ensureHarborPlatformPublic(InstallTask task, HarborInstallRequest harbor) {
        try {
            // 按本次安装的访问地址和 HTTPS 开关设置平台项目公开读，避免读取旧入口。
            harborRegistry.ensurePlatformPublic(task.clusterId(), HarborValues.harborAuthority(harbor),
                    Boolean.TRUE.equals(harbor.getHttps()));
            return null;
        } catch (RuntimeException failure) {
            log.warn("组件 {} 设置公共项目匿名拉取失败，异常类型 {}", task.id(), failure.getClass().getSimpleName());
            return "未能设置公共项目匿名拉取，请核对 Harbor 项目权限";
        }
    }

    /** 同步失败的租户可从镜像项目面板重试，保留成功的安装记录和本次访问地址。 */
    private String syncHarborTenants(InstallTask task, HarborInstallRequest harbor) {
        try {
            // 本次成功记录尚未写入，用本次地址和协议访问 Harbor。重装时需重建旧凭据对应的机器人。
            HarborRegistryService.SyncResult sync = harborRegistry.ensureAll(
                    task.clusterId(), HarborValues.harborAuthority(harbor), Boolean.TRUE.equals(harbor.getHttps()),
                    task.action() == ComponentAction.INSTALL);
            if (sync.failed() > 0) {
                return sync.failed() + " 个租户的镜像项目/凭据同步失败（见「镜像项目」面板，可重试）";
            }
            return null;
        } catch (Exception e) {
            log.warn("组件 {} 安装成功，但 Harbor 租户同步失败", task.id(), FailureDiagnostics.diagnostic(e));
            return "镜像项目/凭据同步失败（见「镜像项目」面板，可重试）";
        }
    }

    /** 仅在 UPGRADE 操作后刷新原有垃圾回收计划，失败提示不包含 Harbor 的原始响应。 */
    private String refreshHarborGcSchedule(InstallTask task, HarborInstallRequest harbor) {
        if (task.action() != ComponentAction.UPGRADE) {
            return null;
        }
        try {
            // 升级可能变更 Harbor 入口，刷新时仍使用本次表单中的访问地址。
            if (harborRegistry.refreshGcSchedule(task.clusterId(), HarborValues.harborAuthority(harbor),
                    Boolean.TRUE.equals(harbor.getHttps()))) {
                return "已按原策略刷新 Harbor GC 定时任务";
            }
            return null;
        } catch (RuntimeException e) {
            // 连接异常与响应可能含敏感信息，只记录异常类型。
            log.warn("组件 {} 升级成功，但 Harbor GC 定时任务刷新失败 ({})", task.id(), e.getClass().getSimpleName());
            return "Harbor GC 定时任务刷新失败，请在 Harbor 中检查并重新保存原清理计划";
        }
    }
}
