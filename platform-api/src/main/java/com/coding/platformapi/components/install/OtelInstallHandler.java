package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.platformapi.app.AppServiceFeatures;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.OtelObjects;
import com.coding.platformapi.components.OtelRecipe;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.EsConfig;
import com.coding.platformapi.models.ObjectStorageBucketRef;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.ObjectStorageCreateBucket;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.SecretRef;
import com.coding.platformapi.models.TempoStorageConfig;
import com.coding.platformapi.services.ObjectStorageService;
import com.coding.platformapi.services.TenantService;
import com.coding.platformapi.services.validation.K8sQuantity;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URISyntaxException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;
import static com.coding.platformapi.components.install.InstallSupport.firstNonNull;
import static com.coding.platformapi.components.install.InstallSupport.isBlank;

/** 处理采集器、Tempo 和 ES。卷校验后才准备存储，凭据只交给本次请求的执行步骤。 */
@Component("otel-operator")
@RequiredArgsConstructor
@Slf4j
public final class OtelInstallHandler implements ComponentInstallHandler, ComponentInstallHandler.Prepared {

    private static final int DEFAULT_OTEL_REPLICAS = 1;
    /** K8s quantity 的轻量校验（CPU：200m / 1；内存：256Mi / 1Gi） */
    private static final Pattern QUANTITY =
            Pattern.compile("\\d+(\\.\\d+)?(m|k|M|G|T|P|E|Ki|Mi|Gi|Ti|Pi|Ei)?");
    private static final String DEFAULT_ES_ENDPOINT = "https://es-es-http.default.svc:9200";
    private static final String INVALID_TEMPO_ENDPOINT =
            "Tempo 地址必须是主机名或 IP 加端口（如 tempo.monitor.svc:4317），端口范围为 1..65535";
    private static final String INVALID_ES_ENDPOINT =
            "ES 地址必须是完整的 http:// 或 https:// 服务地址，可带端口和路径，不能包含凭据、查询参数或片段";
    /** Tempo 用独立桶，不与 Thanos 共用（Thanos 的桶是 thanos） */
    private static final String DEFAULT_MINIO_BUCKET = "tempo";
    private static final String DEFAULT_TEMPO_RETENTION = "168h";
    private static final String DEFAULT_TEMPO_TLS_MODE = "plaintext";
    private static final List<String> TEMPO_TLS_MODES =
            List.of("plaintext", "tls", "tls-skip-verify");
    /** Tempo/collector 的命名空间：凭证 Secret 必须落在这里，Pod 才能挂到 */
    private static final String OTEL_NAMESPACE = "monitor";
    /** Tempo chart 的 extraEnvFrom 指向它（平台两种存储模式都写这一个名字） */
    private static final String TEMPO_OBJSTORE_SECRET = "platform-tempo-objstore";

    private final K8sComponentClient client;
    private final ObjectStorageService objectStorage;
    private final TenantService tenantService;
    private final InstallTelemetry telemetry;
    private final PlatformComponentOperationMapper operations;

    @Override
    public UninstallPlan uninstallPlan(ComponentRecipe recipe) {
        if (!"BUSINESS".equals(recipe.profile())) {
            return null;
        }
        return new UninstallPlan(List.of(ComponentReleases.OTEL),
                "移除业务集群的 OTel Operator、三种注入模板、两个采集器及平台网关采集规则，停止日志和链路采集。",
                "保留 CRD、命名空间、ES 凭据和外部存储数据。管理集群的 Tempo 不在卸载范围内。");
    }

    @Override
    public void requireUnused(String clusterId) {
        // 同时检查应用整体追踪和服务级日志、注入配置，包括尚未生成工作负载的草稿。
        ComponentUsage.check(operations.selectComponentConsumers(clusterId, true), OtelInstallHandler::usesOtel);
    }

    private static boolean usesOtel(String source, Map<String, Object> config) {
        // 复用保存表单时的功能判定，避免把保留的语言和采样率当成启用采集。
        Set<String> features = "APPLICATION".equals(source)
                ? AppSettings.required(config) : AppServiceFeatures.required(config);
        return features.contains(AppServiceFeatures.OTEL_COLLECTION) || features.contains(AppServiceFeatures.OTEL_LOGS);
    }

    @Override
    public Prepared prepareInputs(InstallForm form) {
        // 先按原顺序检查卷，不在表单回填时创建存储资源。
        return this;
    }

    @Override
    public List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
        // 已有卷模板只与成功记录比较，失败尝试不限制重试表单。
        OtelValues.validateTempoPersistence(merged, form.history().lastSuccess());
        return merged;
    }

    @Override
    public Prepared afterStorage(InstallForm form) {
        String clusterId = form.request().getClusterId();
        OtelRecipe recipe = form.recipe().otel();
        if (recipe == null) {
            return new OtelInstall(clusterId, null, null, null);
        }
        OtelInstallRequest requested = form.request().getOtel();
        OtelInstallRequest req = requested == null ? new OtelInstallRequest() : requested;
        // 从历史快照逐项补齐本次未提交的采集配置。
        OtelInstallRequest prev = OtelValues.otelOf(form.history().platformInputs().get("otel"));
        // 采样、网关资源和传输方式必须在准备对象存储前通过校验。
        OtelInstallRequest out = resolveCollector(req, prev, recipe);

        TempoStorageConfig selected = req.getTempoStorage();
        TempoStorageConfig saved = prev == null ? null : prev.getTempoStorage();
        // 单独安装采集器时忽略存储表单。外部存储只校验连接参数和 Secret 引用。
        TempoStorageConfig storage = recipe.tempoInstall() ? resolveTempoStorage(selected, saved) : null;
        // 合并历史 ES 配置后再判断是否校验，避免因日志参数错误在建桶或发证后才退出。
        out.setEs(resolveEs(req.getEs(), prev == null ? null : prev.getEs(), out.getLogsEnabled()));
        String physicalBucket = storage == null ? null : storage.getBucketName();
        if (storage != null && TempoStorageConfig.SOURCE_PLATFORM.equals(storage.getSource())) {
            // 先确认集群具备 S3 入口，缺失时不能创建桶或发放凭据。
            String endpoint = objectStorage.s3Endpoint(clusterId);
            if (isBlank(endpoint)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "集群还没有对象存储连接地址：请先在「集群组件」里安装对象存储（或改用外部地址）");
            }
            InstallSupport.requireSafeAddress("Tempo 存储", endpoint);
            // 原桶必须仍属于同一租户和集群。存在历史绑定时，删除后重建的同名桶也不能接管。
            ObjectStorageBucketView bucket = resolveTempoBucket(clusterId, form.operator(), storage, saved);
            storage.setTenantId(bucket.getTenantId());
            storage.setBucketId(bucket.getId());
            physicalBucket = bucket.getBucket();
            // 渲染和快照只需要桶标识、连接设置及专用 Secret 引用。
            storage.setEndpoint(OtelValues.tempoMinioHost(endpoint));
            storage.setPlaintext(!endpoint.startsWith("https://"));
            storage.setInsecureSkipVerify(true);
            storage.setCredentialSecret(new SecretRef(OTEL_NAMESPACE, TEMPO_OBJSTORE_SECRET));
        }
        out.setTempoStorage(storage);
        return new OtelInstall(clusterId, out, form.operator(), physicalBucket);
    }

    /** 只携带签发所需的操作者和桶绑定，排队中的任务不持有密钥。 */
    @RequiredArgsConstructor
    private final class OtelInstall implements Prepared {
        private final String clusterId;
        private final OtelInstallRequest otel;
        private final String operator;
        private final String physicalBucket;

        @Override
        public List<ReleaseSpec> resolveValues(List<ReleaseSpec> releases, Map<String, String> variables) {
            // 未配置采集表单时沿用通用渲染，避免给首次引导添加自定义对象。
            return otel == null
                    ? InstallValues.resolve(releases, variables)
                    : OtelValues.resolve(releases, variables, otel, physicalBucket);
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            if (otel != null) {
                // 只保存可回填的采集参数和 Secret 引用。
                platform.put("otel", OtelValues.otelSnapshot(otel));
            }
        }

        @Override
        public void beforeInstall(List<ReleaseSpec> releases) {
            // 操作入库、任务启动和权限复核成功后，才为平台桶签发本次使用的凭据。
            prepareTempoSecret(clusterId, otel, operator);
            // 只有启用日志采集的 Collector 才需要同步 ES 凭据。
            prepareOtelEsSecret(clusterId, otel);
        }

        @Override
        public String afterInstall(InstallTask task) {
            // 指标采集规则缺失或配置失败不影响入口追踪。
            applyOtelServiceMonitor(task);
            // 先尝试本次设置的采样率，缺省时使用已生效的配置。
            telemetry.applyIngressTelemetry(task, otel);
            return null;
        }
    }

    /** 按表单、历史、默认值的顺序解析采集目标、网关资源和传输设置。 */
    private static OtelInstallRequest resolveCollector(OtelInstallRequest req, OtelInstallRequest prev,
                                                       OtelRecipe recipe) {
        OtelInstallRequest out = new OtelInstallRequest();
        // 业务集群可指向已有的 Tempo，地址没有默认值时必须显式填写。
        out.setTempoEndpoint(firstNonBlank(req.getTempoEndpoint(),
                prev == null ? null : prev.getTempoEndpoint(), recipe.tempoEndpointDefault()));
        if (isBlank(out.getTempoEndpoint())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请填写 Tempo 地址（collector 的 traces 导出目标）");
        }
        // 用 URI 的主机部分解析裸地址，保留方括号 IPv6。Tempo 的 gRPC 目标必须带端口且不能带路径。
        URI tempo = collectorEndpoint("//" + out.getTempoEndpoint(), INVALID_TEMPO_ENDPOINT);
        if (tempo.getPort() < 1 || !tempo.getRawPath().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, INVALID_TEMPO_ENDPOINT);
        }
        // 采样率按百分比提交，渲染 Instrumentation 时才转换为比例。
        out.setSamplingPercentage(firstNonNull(req.getSamplingPercentage(),
                prev == null ? null : prev.getSamplingPercentage(), InstallTelemetry.DEFAULT_OTEL_SAMPLING));
        if (out.getSamplingPercentage() < 1 || out.getSamplingPercentage() > 100) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "采样率必须在 1..100 之间（收到 " + out.getSamplingPercentage() + "）");
        }
        out.setGatewayReplicas(firstNonNull(req.getGatewayReplicas(),
                prev == null ? null : prev.getGatewayReplicas(), DEFAULT_OTEL_REPLICAS));
        if (out.getGatewayReplicas() < 1 || out.getGatewayReplicas() > 10) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Gateway 副本数必须在 1..10 之间（收到 " + out.getGatewayReplicas() + "）");
        }
        // 旧快照未记录日志开关时，仍然默认关闭日志采集。
        Boolean logs = req.getLogsEnabled() != null ? req.getLogsEnabled()
                : prev != null && prev.getLogsEnabled() != null ? prev.getLogsEnabled() : Boolean.FALSE;
        out.setLogsEnabled(logs);
        out.setTempoRetention(firstNonBlank(req.getTempoRetention(),
                prev == null ? null : prev.getTempoRetention(), DEFAULT_TEMPO_RETENTION));
        if (!out.getTempoRetention().matches("\\d+[hms]")) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Tempo 保留期必须是 Go duration（如 168h）：" + out.getTempoRetention());
        }
        out.setTempoTlsMode(firstNonBlank(req.getTempoTlsMode(),
                prev == null ? null : prev.getTempoTlsMode(), DEFAULT_TEMPO_TLS_MODE));
        if (!TEMPO_TLS_MODES.contains(out.getTempoTlsMode())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Tempo TLS 模式只支持 " + String.join(" / ", TEMPO_TLS_MODES));
        }
        // 分别补齐采集网关的 CPU 和内存请求量、上限，再校验资源量格式。
        OtelObjects.GatewayResources gatewayResources = resolveGatewayResources(req, prev);
        out.setGatewayCpuRequest(gatewayResources.cpuRequest());
        out.setGatewayMemoryRequest(gatewayResources.memoryRequest());
        out.setGatewayCpuLimit(gatewayResources.cpuLimit());
        out.setGatewayMemoryLimit(gatewayResources.memoryLimit());
        return out;
    }

    /**
     * collector gateway 的资源限制：表单 &gt; 上次成功 &gt; 平台默认；四个都必须是合法 quantity
     * （写错时 K8s 会拒绝整个 CR，装到一半失败，不如在这里先拒）。
     */
    private static OtelObjects.GatewayResources resolveGatewayResources(OtelInstallRequest req,
                                                                        OtelInstallRequest prev) {
        OtelObjects.GatewayResources defaults = OtelObjects.GatewayResources.DEFAULT;
        String cpuRequest = firstNonBlank(req.getGatewayCpuRequest(),
                prev == null ? null : prev.getGatewayCpuRequest(), defaults.cpuRequest());
        String memoryRequest = firstNonBlank(req.getGatewayMemoryRequest(),
                prev == null ? null : prev.getGatewayMemoryRequest(), defaults.memoryRequest());
        String cpuLimit = firstNonBlank(req.getGatewayCpuLimit(),
                prev == null ? null : prev.getGatewayCpuLimit(), defaults.cpuLimit());
        String memoryLimit = firstNonBlank(req.getGatewayMemoryLimit(),
                prev == null ? null : prev.getGatewayMemoryLimit(), defaults.memoryLimit());
        for (String value : List.of(cpuRequest, memoryRequest, cpuLimit, memoryLimit)) {
            if (value == null || !QUANTITY.matcher(value).matches()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "collector 网关的资源写法不合法（CPU 如 200m / 1，内存如 256Mi / 1Gi）：" + value);
            }
        }
        // 按基础单位比较合并后的值，允许 1000m 与 1、1024Mi 与 1Gi 这样的等量写法。
        if (K8sQuantity.compare(cpuRequest, cpuLimit) > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "采集网关的 CPU 请求量不能超过 CPU 上限");
        }
        if (K8sQuantity.compare(memoryRequest, memoryLimit) > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "采集网关的内存请求量不能超过内存上限");
        }
        return new OtelObjects.GatewayResources(cpuRequest, memoryRequest, cpuLimit, memoryLimit);
    }

    /** 平台存储只解析逻辑桶名，外部存储必须提供地址、桶和同命名空间的凭据引用。 */
    private static TempoStorageConfig resolveTempoStorage(TempoStorageConfig requested, TempoStorageConfig prev) {
        TempoStorageConfig out = new TempoStorageConfig();
        // 回放缺失绑定的快照时不能套用首装默认值，更不能给其他租户的同名桶发证。
        if (prev != null && (isBlank(prev.getSource()) || isBlank(prev.getBucketName())
                || TempoStorageConfig.SOURCE_PLATFORM.equals(prev.getSource())
                && (isBlank(prev.getTenantId()) || isBlank(prev.getBucketId())))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Tempo 存储桶绑定不完整，请核对安装记录");
        }
        // 优先使用本次选择的存储来源，其次沿用历史配置，缺省时使用平台对象存储。
        String source = firstNonBlank(
                requested == null ? null : requested.getSource(),
                prev == null ? null : prev.getSource(),
                TempoStorageConfig.SOURCE_PLATFORM);
        if (!TempoStorageConfig.SOURCE_PLATFORM.equals(source)
                && !TempoStorageConfig.SOURCE_EXTERNAL.equals(source)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Tempo 存储来源只支持 " + TempoStorageConfig.SOURCE_PLATFORM + " / "
                            + TempoStorageConfig.SOURCE_EXTERNAL + "（收到 " + source + "）");
        }
        out.setSource(source);
        // 切换来源时不沿用另一种存储的地址和凭据引用。
        TempoStorageConfig sameSource = prev != null && source.equals(prev.getSource()) ? prev : null;
        String name = firstNonBlank(requested == null ? null : requested.getBucketName(),
                sameSource == null ? null : sameSource.getBucketName(), DEFAULT_MINIO_BUCKET);
        if (TempoStorageConfig.SOURCE_PLATFORM.equals(source)) {
            out.setBucketName(name.trim().toLowerCase(Locale.ROOT));
            out.setTenantId(firstNonBlank(requested == null ? null : requested.getTenantId(),
                    sameSource == null ? null : sameSource.getTenantId()));
            return out;
        }

        String endpoint = firstNonBlank(
                requested == null ? null : requested.getEndpoint(),
                sameSource == null ? null : sameSource.getEndpoint());
        InstallSupport.requireSafeAddress("Tempo 存储", endpoint);
        // Tempo 的 s3.endpoint 只接受 host:port，传输方式单独保存。
        out.setEndpoint(OtelValues.tempoMinioHost(endpoint));
        out.setBucketName(name);
        // 传输方式：表单显式选择优先；没传（旧调用/旧快照）才按 endpoint 的 scheme 推断
        Boolean plaintext = requested != null ? requested.getPlaintext() : null;
        if (plaintext == null && sameSource != null) {
            plaintext = sameSource.getPlaintext();
        }
        if (plaintext == null) {
            plaintext = tempoMinioPlaintext(endpoint);
        }
        out.setPlaintext(plaintext);
        SecretRef secret = requested != null && requested.getCredentialSecret() != null
                ? requested.getCredentialSecret()
                : sameSource == null ? null : sameSource.getCredentialSecret();
        out.setCredentialSecret(secret);
        out.setInsecureSkipVerify(requested != null
                ? requested.isInsecureSkipVerify()
                : sameSource == null || sameSource.isInsecureSkipVerify());
        if (isBlank(out.getEndpoint()) || isBlank(out.getBucketName())
                || secret == null || isBlank(secret.getNamespace()) || isBlank(secret.getName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请填写 MinIO 地址/桶，并选择 Tempo 的凭证 Secret");
        }
        if (!OTEL_NAMESPACE.equals(secret.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Tempo 的凭证 Secret 必须放在 " + OTEL_NAMESPACE + " 命名空间");
        }
        return out;
    }

    /** 首装或显式换桶才允许建桶。绑定后只允许为原桶发证，避免误用其他租户或同名新桶。 */
    private ObjectStorageBucketView resolveTempoBucket(String clusterId, String operator,
                                                       TempoStorageConfig storage, TempoStorageConfig saved) {
        String tenantId = isBlank(storage.getTenantId()) ? defaultTenantId() : storage.getTenantId();
        String name = storage.getBucketName();
        String physical = ObjectStorageService.bucketName(tenantId, name);
        boolean replay = saved != null && TempoStorageConfig.SOURCE_PLATFORM.equals(saved.getSource())
                && name.equals(saved.getBucketName()) && tenantId.equals(saved.getTenantId());

        // 只查询目标租户。重放先按桶 ID 查找，再复核名称，避免把新建的同名桶当成原桶。
        ObjectStorageBucketView bucket = objectStorage.listBuckets(clusterId, tenantId).stream()
                .filter(row -> replay ? saved.getBucketId().equals(row.getId()) : physical.equals(row.getBucket()))
                .findFirst().orElse(null);
        if (bucket == null && !replay) {
            ObjectStorageCreateBucket body = new ObjectStorageCreateBucket();
            body.setClusterId(clusterId);
            body.setTenantId(tenantId);
            body.setName(name);
            body.setDisplayName("Tempo " + name);
            bucket = objectStorage.createBucket(body, operator);
        }
        if (bucket == null || isBlank(bucket.getId()) || !"ACTIVE".equals(bucket.getStatus())
                || !clusterId.equals(bucket.getClusterId()) || !tenantId.equals(bucket.getTenantId())
                || !physical.equals(bucket.getBucket())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Tempo 存储桶不存在或归属已变更，请确认存储配置");
        }
        return bucket;
    }

    /** 优先使用 default 租户，只有一个租户时可直接确定归属。多个候选不能按查询顺序选择。 */
    private String defaultTenantId() {
        List<PlatformTenant> tenants = tenantService.list();
        if (tenants.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "还没有任何租户：平台对象存储的桶必须归属某个租户，请先创建租户");
        }
        if (tenants.size() == 1) {
            return tenants.getFirst().getId();
        }
        return tenants.stream().filter(t -> "default".equals(t.getName())).findFirst()
                .map(PlatformTenant::getId)
                .orElseThrow(() -> new CloudPlatformException(EnumResponseType.ERROR,
                        "未找到默认租户，请明确指定 Tempo 存储桶的归属租户"));
    }

    /** 解析组件所需的 Elasticsearch 配置。 */
    private static EsConfig resolveEs(EsConfig requested, EsConfig prev, Boolean logs) {
        EsConfig out = new EsConfig();
        out.setEndpoint(firstNonBlank(
                requested == null ? null : requested.getEndpoint(),
                prev == null ? null : prev.getEndpoint(), DEFAULT_ES_ENDPOINT));
        SecretRef secret = requested != null && requested.getCredentialSecret() != null
                ? requested.getCredentialSecret()
                : prev == null ? null : prev.getCredentialSecret();
        out.setCredentialSecret(secret);
        out.setInsecureSkipVerify(requested != null
                ? requested.isInsecureSkipVerify()
                : prev == null || prev.isInsecureSkipVerify());
        // 日志关闭仍要保存地址，先排除敏感内容，完整格式和 Secret 只在日志开启时校验。
        InstallSupport.requireSafeAddress("ES", out.getEndpoint());
        if (!Boolean.TRUE.equals(logs)) {
            return out;
        }
        // ES 允许省略默认端口和使用代理路径，认证信息只从 monitor 中的 Secret 读取。
        URI es = collectorEndpoint(out.getEndpoint(), INVALID_ES_ENDPOINT);
        if (!"http".equals(es.getScheme()) && !"https".equals(es.getScheme())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, INVALID_ES_ENDPOINT);
        }
        if (secret == null || isBlank(secret.getNamespace()) || isBlank(secret.getName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择 ES 凭证 Secret");
        }
        if (!OTEL_NAMESPACE.equals(secret.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "ES 的凭证 Secret 必须放在 " + OTEL_NAMESPACE + " 命名空间");
        }
        return out;
    }

    /** 只校验导出地址的结构，不解析集群内 DNS。省略端口和显式写空端口需要区分。 */
    private static URI collectorEndpoint(String address, String error) {
        URI uri;
        try {
            uri = new URI(address);
        } catch (URISyntaxException invalid) {
            // 解析异常会包含原始输入，不能把可能含凭据的地址带入响应或日志。
            throw new CloudPlatformException(EnumResponseType.ERROR, error);
        }
        if (uri.getHost() == null || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || uri.getRawAuthority().endsWith(":")
                || uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new CloudPlatformException(EnumResponseType.ERROR, error);
        }
        return uri;
    }

    /** 旧调用兜底：endpoint 带 {@code http://} 前缀视为明文（新表单用 plaintext 字段显式选择） */
    private static boolean tempoMinioPlaintext(String endpoint) {
        return endpoint != null && endpoint.trim().startsWith("http://");
    }

    /** 平台存储使用新发放的密钥，外部存储由执行面读取用户选定的源 Secret。 */
    private void prepareTempoSecret(String clusterId, OtelInstallRequest otel, String operator) {
        if (otel == null || otel.getTempoStorage() == null) {
            return;
        }
        TempoStorageConfig storage = otel.getTempoStorage();
        if (TempoStorageConfig.SOURCE_PLATFORM.equals(storage.getSource())) {
            // 按已绑定的桶 ID 取证，同名重建的桶不能接管本次安装。
            ObjectStorageBucketRef ref = new ObjectStorageBucketRef();
            ref.setBucketId(storage.getBucketId());
            ObjectCredentialDTO credentials = objectStorage.issueCredential(ref, operator);
            client.applyTempoObjstore(clusterId, null, null, OTEL_NAMESPACE, TEMPO_OBJSTORE_SECRET,
                    credentials.getAccessKey(), credentials.getSecretKey());
            return;
        }
        // 将源 Secret 中的凭据复制到 Tempo 挂载的专用 Secret。
        client.applyTempoObjstore(clusterId, storage.getCredentialSecret().getNamespace(),
                storage.getCredentialSecret().getName(), OTEL_NAMESPACE, TEMPO_OBJSTORE_SECRET);
    }

    /** 只有启用日志采集的 Collector 才需要 ES 凭据。 */
    private void prepareOtelEsSecret(String clusterId, OtelInstallRequest otel) {
        if (otel == null || !Boolean.TRUE.equals(otel.getLogsEnabled())) {
            return;
        }
        EsConfig es = otel.getEs();
        // 同步到采集器引用的固定 Secret，并指定使用该凭据的网关。
        client.applyOtelEsSecret(clusterId, es.getCredentialSecret().getNamespace(),
                es.getCredentialSecret().getName(), OTEL_NAMESPACE, "platform-otel-es", OtelObjects.GATEWAY);
    }

    /** 采集器指标抓取依赖 ServiceMonitor CRD，缺失或写入失败时保留安装结果。 */
    private void applyOtelServiceMonitor(InstallTask task) {
        String clusterId = task.clusterId();
        try {
            // 执行面返回 false 表示集群没有部署 ServiceMonitor CRD。
            if (!client.applyOtelServiceMonitor(clusterId, OTEL_NAMESPACE)) {
                log.info("集群 {} 没有 ServiceMonitor CRD，跳过 collector 指标抓取配置", clusterId);
            }
        } catch (Exception e) {
            log.warn("组件 {} 安装成功但 ServiceMonitor 下发失败（不影响操作结果）",
                    task.id(), FailureDiagnostics.diagnostic(e));
        }
    }
}
