package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.platformapi.app.AppServiceFeatures;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.MonitoringStorage;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.components.ValueTemplate;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ThanosInstallRequest;
import com.coding.platformapi.services.AlertGateway;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;
import static com.coding.platformapi.components.install.InstallSupport.isBlank;

/** Prometheus 安装表单、监控存储、Thanos 配置和安装后的平台告警联动。 */
@Component("prometheus-operator")
public final class PrometheusInstallHandler implements ComponentInstallHandler {

    /** 与管理集群 Thanos Chart 的 global.objstore.secretName 一致。 */
    private static final String THANOS_OBJSTORE_SECRET = "platform-thanos-objstore";

    private final K8sClient k8s;
    private final K8sComponentClient client;
    private final PlatformComponentOperationMapper operations;
    private final String alertGatewayUrls;
    private final String alertWebhookToken;

    public PrometheusInstallHandler(K8sClient k8s, K8sComponentClient client,
                                    PlatformComponentOperationMapper operations,
                                    @Value("${platform.alert.webhook.gateway-urls:}") String alertGatewayUrls,
                                    @Value("${platform.alert.webhook.token:}") String alertWebhookToken) {
        this.operations = operations;
        this.k8s = k8s;
        this.client = client;
        this.alertGatewayUrls = alertGatewayUrls;
        this.alertWebhookToken = alertWebhookToken;
    }

    @Override
    public UninstallPlan uninstallPlan(ComponentRecipe recipe) {
        if (!"BUSINESS".equals(recipe.profile())) {
            return null;
        }
        return new UninstallPlan(List.of(ComponentReleases.PROMETHEUS),
                "移除业务集群监控栈、自带规则和平台告警回调，停止本集群指标采集、远程写入和告警。",
                "保留监控 CRD、命名空间、持久卷及平台告警令牌。远端 Thanos 和已上报数据不受卸载操作影响。");
    }

    @Override
    public void requireUnused(String clusterId) {
        // 草稿、部署失败或已缩容的应用和中间件都可能在下次发布时创建采集规则。
        ComponentUsage.check(operations.selectComponentConsumers(clusterId, false), PrometheusInstallHandler::usesMetrics);
    }

    private static boolean usesMetrics(String source, Map<String, Object> config) {
        // 中间件直接使用指标开关。应用服务沿用发布校验，必须有服务端口才生成 ServiceMonitor。
        return "MIDDLEWARE".equals(source) ? Boolean.TRUE.equals(config.get("metricsEnabled"))
                : AppServiceFeatures.required(config).contains(AppServiceFeatures.SERVICE_MONITOR);
    }

    /** 先确定告警目标，再解析远程写入地址和管理集群的 Thanos 对象存储引用。 */
    @Override
    public Prepared prepareInputs(InstallForm form) {
        ComponentApplyRequest request = form.request();
        ComponentRecipe recipe = form.recipe();
        Map<String, Object> previous = form.history().platformInputs();
        Map<String, String> variables = form.variables();
        // 仅启用平台告警时才要求网关配置，历史地址仍需在当前候选列表中。
        String webhook = recipe.platformAlerting()
                ? AlertGateway.resolve(alertGatewayUrls, request.getAlertWebhookUrl(),
                        asString(previous.get("alertWebhookUrl"))) : null;
        // 启用远程写入时，先检查公共模板使用的地址，再校验管理集群的对象存储。
        String receiveUrl = variables.get(ValueTemplate.THANOS_RECEIVE_URL);
        if (recipe.thanosRemoteWrite() && (receiveUrl == null || receiveUrl.isBlank())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请填写 Thanos Receive 地址（Prometheus 的 remoteWrite 目标）");
        }
        // 仅随配方安装 Thanos 时校验桶和源 Secret，业务集群不下发这份凭据。
        ThanosInstallRequest thanos = null;
        if (recipe.thanosInstall()) {
            // 从快照补齐本次未填写的端点、凭据名称和桶名。
            thanos = resolveThanosInstall(request.getThanosInstall(), previous.get("thanosInstall"));
            // 源凭据必须位于配方里 Thanos 所在的命名空间。
            validateThanos(thanos, recipe.releases());
            // 本次提交和快照回填的存储端点都不能携带账号、查询参数或片段。
            InstallSupport.requireSafeAddress("Thanos 存储", thanos.getEndpoint());
        }
        return new MonitoringInstall(request.getClusterId(), recipe, webhook, receiveUrl, thanos);
    }

    /** 每次安装持有独立的表单结果，异步阶段不再读取原始请求。 */
    @RequiredArgsConstructor
    private final class MonitoringInstall implements Prepared {
        private final String clusterId;
        private final ComponentRecipe recipe;
        private final String webhook;
        private final String receiveUrl;
        private final ThanosInstallRequest thanos;

        @Override
        public InstallValues beforeMerge(InstallForm form, InstallValues values) {
            Map<String, Object> editable = values.editable();
            Map<String, Map<String, Object>> previousValues = values.previous();
            boolean installed = form.history().lastSuccess() != null;
            // 成功快照中的卷已生效。首次安装失败时，允许重选存储类和节点。
            MonitoringStorage.check(recipe.releases(), editable, installed ? previousValues : Map.of(), clusterId, k8s);
            if (!installed && form.history().baseline() != null) {
                // 先清理本次取消的选择，防止后续合并时又从失败快照恢复。
                MonitoringStorage.clearRetrySelections(previousValues, editable);
            }
            return values;
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            if (recipe.platformAlerting() && webhook != null) {
                platform.put("alertWebhookUrl", webhook);
            }
            if (recipe.thanosRemoteWrite() && receiveUrl != null) {
                platform.put("thanosReceiveUrl", receiveUrl);
            }
            if (thanos == null) {
                return;
            }
            // 保留旧快照的字段名和顺序，凭据内容始终留在集群。
            Map<String, Object> storage = new LinkedHashMap<>();
            storage.put("namespace", thanos.getNamespace());
            storage.put("secretName", thanos.getSecretName());
            storage.put("endpoint", thanos.getEndpoint());
            storage.put("bucket", thanos.getBucket());
            storage.put("insecureSkipVerify", thanos.isInsecureSkipVerify());
            platform.put("thanosInstall", storage);
        }

        @Override
        public void beforeInstall(List<ReleaseSpec> releases) {
            if (thanos == null) {
                return;
            }
            // 按实际下发的 Thanos release 定位目标命名空间。
            String namespace = thanosReleaseNamespace(releases);
            // 执行面读取源 Secret 并生成 Chart 挂载的对象存储配置。
            client.applyThanosObjstore(clusterId, thanos.getNamespace(), thanos.getSecretName(),
                    thanos.getEndpoint(), thanos.getBucket(), thanos.isInsecureSkipVerify(),
                    namespace, THANOS_OBJSTORE_SECRET);
        }

        @Override
        public String afterInstall(InstallTask task) {
            if (!recipe.platformAlerting()) {
                return null;
            }
            try {
                // 告警对象使用配方首个 release 的命名空间。
                String namespace = task.releases().getFirst().namespace();
                // Alertmanager 会自行添加 Bearer 前缀，避免重复拼接。
                String token = stripBearer(alertWebhookToken);
                if (token == null || token.isBlank()) {
                    throw new IllegalStateException("platform.alert.webhook.token 未配置");
                }
                if (webhook == null || webhook.isBlank()) {
                    throw new IllegalStateException("平台告警回调地址为空");
                }
                if (!webhook.startsWith("http://") && !webhook.startsWith("https://")) {
                    throw new IllegalStateException("平台告警回调地址必须以 http:// 或 https:// 开头");
                }
                String separator = webhook.contains("?") ? "&" : "?";
                // 保留查询参数，追加集群标识供平台区分告警来源。
                client.applyPlatformAlerting(clusterId, namespace,
                        webhook + separator + "clusterId=" + clusterId, token);
                return null;
            } catch (Exception e) {
                // 执行面已安装成功，但平台告警联动失败仍要阻止本次操作标为成功。
                throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                        "组件已安装，但平台告警联动配置失败，请核对回调地址、凭据和集群权限", e);
            }
        }
    }

    /** 对象存储连接参数必须齐全，且源 Secret 与安装目标同命名空间。 */
    private static void validateThanos(ThanosInstallRequest thanos, List<ReleaseSpec> releases) {
        if (thanos == null || isBlank(thanos.getNamespace()) || isBlank(thanos.getSecretName())
                || isBlank(thanos.getEndpoint()) || isBlank(thanos.getBucket())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请选择对象存储凭证 Secret（monitor 命名空间），并填写 MinIO 地址和桶名");
        }
        // 未找到独立的 Thanos release 时，与原安装配方一样使用 monitor。
        String namespace = thanosReleaseNamespace(releases);
        if (!namespace.equals(thanos.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "对象存储凭证 Secret 必须放在 Thanos 的命名空间（" + namespace + "）");
        }
    }

    /** 从历史快照的 {@code __platform.thanosInstall} 补齐表单缺少的连接信息。 */
    private static ThanosInstallRequest resolveThanosInstall(ThanosInstallRequest requested, Object previous) {
        Map<?, ?> prev = previous instanceof Map<?, ?> map ? map : Map.of();
        if (requested == null && prev.isEmpty()) {
            return null;
        }
        ThanosInstallRequest out = new ThanosInstallRequest();
        // 四个文本字段各自回填，局部修改桶名时仍保留未提交的源 Secret 和端点。
        out.setNamespace(firstNonBlank(requested == null ? null : requested.getNamespace(),
                asString(prev.get("namespace"))));
        out.setSecretName(firstNonBlank(requested == null ? null : requested.getSecretName(),
                asString(prev.get("secretName"))));
        out.setEndpoint(firstNonBlank(requested == null ? null : requested.getEndpoint(),
                asString(prev.get("endpoint"))));
        out.setBucket(firstNonBlank(requested == null ? null : requested.getBucket(),
                asString(prev.get("bucket"))));
        // 只要提交了 Thanos 表单，就取本次的跳过证书校验开关，整份表单缺省时才沿用快照。
        out.setInsecureSkipVerify(requested != null
                ? requested.isInsecureSkipVerify()
                : Boolean.TRUE.equals(prev.get("insecureSkipVerify")));
        return out;
    }

    private static String thanosReleaseNamespace(List<ReleaseSpec> releases) {
        return releases.stream()
                .filter(r -> r.releaseName().equals("platform-thanos"))
                .map(ReleaseSpec::namespace)
                .findFirst()
                .orElse("monitor");
    }

    private static String stripBearer(String value) {
        return value != null && value.startsWith("Bearer ") ? value.substring(7) : value;
    }
}
