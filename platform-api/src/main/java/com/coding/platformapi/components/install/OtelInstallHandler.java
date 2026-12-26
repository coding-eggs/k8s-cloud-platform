package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.data.models.auth.PlatformTenant;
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
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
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
            return new OtelInstall(clusterId, null, null);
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
        TempoCredentials credentials = null;
        if (storage != null && TempoStorageConfig.SOURCE_PLATFORM.equals(storage.getSource())) {
            // 先确认集群具备 S3 入口，缺失时不能创建桶或发放凭据。
            String endpoint = objectStorage.s3Endpoint(clusterId);
            if (isBlank(endpoint)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "集群还没有对象存储连接地址：请先在「集群组件」里安装对象存储（或改用外部地址）");
            }
            // 优先复用当前租户匹配的桶，找不到时才以发起人身份创建。
            String tenantId = selected != null && !isBlank(selected.getTenantId())
                    ? selected.getTenantId() : saved == null ? null : saved.getTenantId();
            ObjectStorageBucketView bucket = resolveTempoBucket(clusterId, form.operator(), tenantId,
                    storage.getBucketName());
            ObjectStorageBucketRef ref = new ObjectStorageBucketRef();
            ref.setBucketId(bucket.getId());
            // 即使复用已有桶也重新申请访问凭据。原流程在校验 ES 和写入操作记录之前发证。
            ObjectCredentialDTO credential = objectStorage.issueCredential(ref, form.operator());
            log.info("Tempo 使用平台对象存储：集群 {} 桶 {}（操作者 {}）",
                    clusterId, bucket.getBucket(), form.operator());
            credentials = new TempoCredentials(credential.getAccessKey(), credential.getSecretKey());
            // 只把连接设置和专用 Secret 引用交给模板及快照，密钥留给异步任务。
            storage.setEndpoint(OtelValues.tempoMinioHost(endpoint));
            storage.setBucket(bucket.getBucket());
            storage.setPlaintext(!endpoint.startsWith("https://"));
            storage.setInsecureSkipVerify(true);
            storage.setCredentialSecret(new SecretRef(OTEL_NAMESPACE, TEMPO_OBJSTORE_SECRET));
        }
        out.setTempoStorage(storage);
        // 关闭日志采集时仍保留 ES 设置，启用后才校验地址协议和凭据 Secret。
        out.setEs(resolveEs(req.getEs(), prev == null ? null : prev.getEs(), out.getLogsEnabled()));
        return new OtelInstall(clusterId, out, credentials);
    }

    /** 平台发放的凭据与可保存的表单分开，不能用于模板渲染和快照。 */
    @RequiredArgsConstructor
    private final class OtelInstall implements Prepared {
        private final String clusterId;
        private final OtelInstallRequest otel;
        private final TempoCredentials credentials;

        @Override
        public List<ReleaseSpec> resolveValues(List<ReleaseSpec> releases, Map<String, String> variables) {
            // 未配置采集表单时沿用通用渲染，避免给首次引导添加自定义对象。
            return otel == null
                    ? InstallValues.resolve(releases, variables) : OtelValues.resolve(releases, variables, otel);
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
            // Tempo 优先使用新发放的凭据，外部存储由执行面读取来源 Secret。
            prepareTempoSecret(clusterId, otel, credentials);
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

    /**
     * 平台为 Tempo 发放的凭据，只在本次操作内传递。
     *
     * @param accessKey 访问密钥标识
     * @param secretKey 本次发放的对象存储访问密钥
     */
    private record TempoCredentials(String accessKey, String secretKey) {
        @Override
        public String toString() {
            return "TempoCredentials[已隐藏凭据]";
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
        return new OtelObjects.GatewayResources(cpuRequest, memoryRequest, cpuLimit, memoryLimit);
    }

    /** 平台存储只解析逻辑桶名，外部存储必须提供地址、桶和同命名空间的凭据引用。 */
    private static TempoStorageConfig resolveTempoStorage(TempoStorageConfig requested, TempoStorageConfig prev) {
        TempoStorageConfig out = new TempoStorageConfig();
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

        if (TempoStorageConfig.SOURCE_PLATFORM.equals(source)) {
            // 优先取逻辑桶名。旧快照只保存真实桶名，需先去掉租户前缀，避免拼出新桶。
            String name = firstNonBlank(
                    requested == null ? null : requested.getBucketName(),
                    logicalTempoBucket(requested == null ? null : requested.getBucket()),
                    prev == null ? null : firstNonBlank(prev.getBucketName(),
                            logicalTempoBucket(prev.getBucket())),
                    DEFAULT_MINIO_BUCKET);
            out.setBucketName(name.trim().toLowerCase());
            return out;
        }

        String endpoint = firstNonBlank(
                requested == null ? null : requested.getEndpoint(),
                prev == null ? null : prev.getEndpoint());
        // Tempo 的 s3.endpoint 只接受 host:port：scheme 一律剥掉，传输方式由下面的 plaintext 决定
        out.setEndpoint(OtelValues.tempoMinioHost(endpoint));
        out.setBucket(firstNonBlank(
                requested == null ? null : requested.getBucket(),
                prev == null ? null : prev.getBucket(), DEFAULT_MINIO_BUCKET));
        // 传输方式：表单显式选择优先；没传（旧调用/旧快照）才按 endpoint 的 scheme 推断
        Boolean plaintext = requested != null ? requested.getPlaintext() : null;
        if (plaintext == null && prev != null) {
            plaintext = prev.getPlaintext();
        }
        if (plaintext == null) {
            plaintext = tempoMinioPlaintext(endpoint);
        }
        out.setPlaintext(plaintext);
        SecretRef secret = requested != null && requested.getCredentialSecret() != null
                ? requested.getCredentialSecret()
                : prev == null ? null : prev.getCredentialSecret();
        out.setCredentialSecret(secret);
        out.setInsecureSkipVerify(requested != null
                ? requested.isInsecureSkipVerify()
                : prev == null || prev.isInsecureSkipVerify());
        if (isBlank(out.getEndpoint()) || isBlank(out.getBucket())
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

    /** 按目标集群、租户和逻辑桶名复用或新建 Tempo 的桶。没有指定租户时沿用已有匹配规则。 */
    private ObjectStorageBucketView resolveTempoBucket(String clusterId, String operator,
                                                       String tenantId, String name) {
        // 指定租户时对比完整桶名，未指定时允许匹配带八位租户短码的桶名。
        String wanted = isBlank(tenantId) ? null : ObjectStorageService.bucketName(tenantId, name);
        String pattern = "^t-[0-9a-f]{8}-" + Pattern.quote(name) + "$";
        // 只选取首个完整匹配项，不能仅凭桶名后缀判断。
        ObjectStorageBucketView bucket = objectStorage.listBuckets(clusterId, tenantId).stream()
                .filter(b -> wanted != null
                        ? wanted.equals(b.getBucket())
                        : b.getBucket().matches(pattern))
                .findFirst().orElse(null);
        if (bucket == null) {
            ObjectStorageCreateBucket body = new ObjectStorageCreateBucket();
            body.setClusterId(clusterId);
            // 新桶未指定租户时优先归属 default 租户，找不到时使用列表中的首个租户。
            body.setTenantId(isBlank(tenantId) ? defaultTenantId() : tenantId);
            body.setName(name);
            body.setDisplayName("Tempo " + name);
            // 只有找不到现有桶时才创建，发证使用最终得到的桶标识。
            bucket = objectStorage.createBucket(body, operator);
        }
        return bucket;
    }

    /** 平台桶必须挂在租户名下：没指定就落到 default 租户，没有 default 再取第一个。 */
    private String defaultTenantId() {
        List<PlatformTenant> tenants = tenantService.list();
        return tenants.stream().filter(t -> "default".equals(t.getName())).findFirst()
                .or(() -> tenants.stream().findFirst())
                .map(PlatformTenant::getId)
                .orElseThrow(() -> new CloudPlatformException(EnumResponseType.ERROR,
                        "还没有任何租户：平台对象存储的桶必须归属某个租户，请先创建租户"));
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
        if (Boolean.TRUE.equals(logs)) {
            if (!out.getEndpoint().startsWith("http://") && !out.getEndpoint().startsWith("https://")) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "ES 地址必须以 http:// 或 https:// 开头：" + out.getEndpoint());
            }
            if (secret == null || isBlank(secret.getNamespace()) || isBlank(secret.getName())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "请选择 ES 凭证 Secret");
            }
            if (!OTEL_NAMESPACE.equals(secret.getNamespace())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "ES 的凭证 Secret 必须放在 " + OTEL_NAMESPACE + " 命名空间");
            }
        }
        return out;
    }

    /** 旧调用兜底：endpoint 带 {@code http://} 前缀视为明文（新表单用 plaintext 字段显式选择） */
    private static boolean tempoMinioPlaintext(String endpoint) {
        return endpoint != null && endpoint.trim().startsWith("http://");
    }

    /**
     * 从平台拼出的真实桶名（{@code t-<8 位租户短码>-<逻辑名>}）里剥回逻辑名。
     *
     * <p>旧快照只记了真实全名；编辑表单/升级重放会把它当逻辑名再拼一次，得到
     * {@code t-xxx-t-xxx-tempo} 的新桶。判定规则与建桶时同一条（见
     * {@link TempoStorageConfig#logicalBucket}）。
     */
    private static String logicalTempoBucket(String bucket) {
        return TempoStorageConfig.logicalBucket(TempoStorageConfig.SOURCE_PLATFORM, null, bucket);
    }

    /** 平台存储使用新发放的密钥，外部存储由执行面读取用户选定的源 Secret。 */
    private void prepareTempoSecret(String clusterId, OtelInstallRequest otel, TempoCredentials credentials) {
        if (otel == null || otel.getTempoStorage() == null) {
            return;
        }
        TempoStorageConfig storage = otel.getTempoStorage();
        if (credentials != null) {
            // 直接写入本次发放的密钥，不再读取源 Secret。
            client.applyTempoObjstore(clusterId, null, null, OTEL_NAMESPACE, TEMPO_OBJSTORE_SECRET,
                    credentials.accessKey(), credentials.secretKey());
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
            log.warn("组件 {} 安装成功但 ServiceMonitor 下发失败（不影响操作结果）: {}",
                    task.id(), e.getMessage());
        }
    }
}
