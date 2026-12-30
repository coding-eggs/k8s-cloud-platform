package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ExternalGatewayRequestDTO;
import com.coding.common.models.k8s.dto.HarborExternalSecretsRequestDTO;
import com.coding.common.models.k8s.dto.HarborSecretsRequestDTO;
import com.coding.common.models.k8s.dto.ImageListItemDTO;
import com.coding.common.models.k8s.dto.ImageRegistryQueryDTO;
import com.coding.common.models.k8s.dto.IstioHttpsRequestDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.OtelEsSecretRequestDTO;
import com.coding.common.models.k8s.dto.OtelServiceMonitorRequestDTO;
import com.coding.common.models.k8s.dto.OtelTelemetryRequestDTO;
import com.coding.common.models.k8s.dto.OtelTelemetryStateDTO;
import com.coding.common.models.k8s.dto.PlatformAlertingRequestDTO;
import com.coding.common.models.k8s.dto.SeaweedAdminSecretRequestDTO;
import com.coding.common.models.k8s.dto.TempoObjstoreRequestDTO;
import com.coding.common.models.k8s.dto.ThanosObjstoreRequestDTO;
import com.coding.common.models.k8s.dto.TlsSecretRequestDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ChartImageCatalogService;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.install.CalicoLifecycle;
import com.coding.k8sserver.components.install.ComponentReleaseInstaller;
import com.coding.k8sserver.components.install.HarborLifecycle;
import com.coding.k8sserver.components.install.IstioLifecycle;
import com.coding.k8sserver.components.install.LonghornLifecycle;
import com.coding.k8sserver.components.install.OtelLifecycle;
import com.coding.k8sserver.components.install.PrometheusLifecycle;
import com.coding.k8sserver.components.install.SeaweedLifecycle;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 集群域 - 组件安装/升级（S3.6，**PLATFORM 边界**）。
 *
 * <p>上游 platform-api 负责组件管理权限和操作记录。这里声明平台边界、校验集群访问范围，
 * 安装器在执行每条 release 前复核当前权限。
 *
 * <p>为什么单开一个类：{@code BoundaryAuthorizationManager} 读 handler 所属类；挂到
 * 集群管理的 PLATFORM 类上虽然边界相同，但安装动作的审计与语义不同，独立成类更清楚。
 *
 * <p><b>失败即停</b>：多 release 的 recipe 里后一个通常依赖前一个（Prometheus → Thanos），
 * 前一个失败还继续装第二个只会留下半个栈。
 */
@Tag(name = "集群域-组件安装", description = "安装/升级集群组件（helm，平台管理员）")
@RequiredArgsConstructor
@RestController
@RequestMapping("/components")
public class ComponentInstallController implements AccessBoundaryAware {

    private final ComponentReleaseInstaller installer;
    private final ResourceAccessResolver accessResolver;
    private final ChartImageCatalogService imageCatalog;
    private final CalicoLifecycle calico;
    private final LonghornLifecycle longhorn;
    private final PrometheusLifecycle prometheus;
    private final SeaweedLifecycle seaweed;
    private final HarborLifecycle harbor;
    private final IstioLifecycle istio;
    private final OtelLifecycle otel;

    /** 声明本控制器采用 PLATFORM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }

    /**
     * 读取 Calico 默认 HostEndpoint 自动创建配置。
     *
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 CalicoHostEndpointStatusDTO
     */
    @GetMapping("/calico-host-endpoint")
    @Operation(summary = "读取 Calico 默认 HostEndpoint 自动创建配置")
    public ResponseData<CalicoHostEndpointStatusDTO> calicoHostEndpoint(@RequestParam String clusterId) {
        accessResolver.assertClusterAccess(clusterId);
        // 查询当前集群的自动创建开关及资源版本。
        return new ResponseData<>(calico.status(clusterId));
    }

    /**
     * 检查 Longhorn 安装前置条件。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 LonghornPlan.Report
     */
    @Operation(summary = "检查 Longhorn 安装前置条件")
    @PostMapping("/longhorn/preflight")
    public ResponseData<LonghornPlan.Report> longhornPreflight(@RequestBody LonghornPlan.Probe request) {
        accessResolver.assertClusterAccess(request.clusterId());
        // 检查本次节点和磁盘计划，不执行 Helm 安装。
        return new ResponseData<>(longhorn.inspect(request));
    }

    /**
     * 只读核对本次卸载涉及的发布、归属和业务占用。
     *
     * @param request API 根据配方构造的卸载目标
     * @return 不含资源原文的版本摘要或阻断原因
     */
    @PostMapping("/uninstall/preflight")
    @Operation(summary = "只读预检组件卸载归属、占用和版本")
    public ResponseData<ComponentUninstallCheck> uninstallPreflight(@RequestBody ComponentInstallRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 平台管理员和发布身份仍由执行面复核，预检不执行 Helm。
        return new ResponseData<>(installer.uninstallPreflight(request));
    }

    /**
     * 校验集群访问范围，按请求顺序执行组件发布。
     *
     * @param request 目标集群、组件操作及有序发布列表
     * @return 整批执行结果和逐条明细，权限复核失败时保留未执行的发布
     */
    @PostMapping("/apply")
    @Operation(summary = "安装、升级或卸载集群组件",
            description = "按指定动作逐条执行并返回发布结果。仅卸载已开放组件的固定发布，执行前复核归属和业务占用")
    public ResponseData<ComponentInstallResultDTO> apply(@RequestBody ComponentInstallRequestDTO request) {
        // 先核对集群访问范围，通过后安装器才可读取管理凭据并逐条复核操作权限。
        accessResolver.assertClusterAccess(request.getClusterId());
        // 保留执行面的逐项结果，供 API 区分安装失败和权限撤销。
        return new ResponseData<>(installer.install(request));
    }

    /**
     * 平台告警联动（S3.6 批②）：把 Alertmanager 接回平台。
     *
     * <p>两个固定名字的对象，幂等 SSA：Secret（共享密钥）+ AlertmanagerConfig（route/receivers）。
     * token 只在这一跳出现，**不进 helm values** —— 否则它会落进操作记录的 values_snapshot（DB 明文）。
     */
    @PostMapping("/platform-alerting")
    @Operation(summary = "下发平台告警联动对象（Secret + AlertmanagerConfig）",
            description = "固定对象名、幂等 SSA；由 platform-api 在 Prometheus 安装成功后调用")
    public ResponseData<Void> platformAlerting(@RequestBody PlatformAlertingRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 在集群内分别配置告警令牌和回调路由。
        prometheus.platformAlerting(request);
        return new ResponseData<>();
    }

    /**
     * Thanos 对象存储配置（S3.6）：读已有凭证 Secret → 拼 {@code objstore.yml} → 写成 chart 挂载的 Secret。
     *
     * <p>凭证只在集群内流动：platform-api 只传 Secret 名与 MinIO 地址/桶，读值和拼装都在这里，
     * 既不经过 platform-api，也不会进操作记录的 values 快照。
     */
    @PostMapping("/thanos-objstore")
    @Operation(summary = "下发 Thanos 对象存储配置（凭证 Secret → objstore.yml）",
            description = "幂等 SSA；由 platform-api 在管理集群安装 Prometheus/Thanos 前调用")
    public ResponseData<Void> thanosObjstore(@RequestBody ThanosObjstoreRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 由执行面读取源凭据并刷新 Thanos 消费方。
        prometheus.thanosObjstore(request);
        return new ResponseData<>();
    }

    /**
     * SeaweedFS admin 管理台的登录凭证 Secret（S3.6）：不存在则生成随机口令，已存在则原样保留。
     *
     * <p>口令只在集群内生成与保存，不经过 platform-api；values 里只用
     * {@code admin.secret.existingSecret} 引用它，因此不会进操作记录的 values 快照。
     */
    @PostMapping("/seaweed-admin-secret")
    @Operation(summary = "确保 SeaweedFS admin 凭证 Secret 存在（随机口令，已存在不轮换）",
            description = "幂等；由 platform-api 在安装/升级开启 admin 管理台的 SeaweedFS 前调用")
    public ResponseData<Void> seaweedAdminSecret(@RequestBody SeaweedAdminSecretRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 首次生成登录凭据，升级时保留已有口令。
        seaweed.seaweedAdminSecret(request);
        return new ResponseData<>();
    }

    /**
     * Harbor 的管理口令与 secretKey（S3.6）：首次安装时生成随机值，已存在则原样保留。
     *
     * <p>⚠️ 已初始化（{@code harbor-core} 存在）但 Secret 缺失时**拒绝**：
     * 重新生成的口令与 Harbor 库里的哈希不一致（secretKey 还牵连库里已加密字段），
     * 同步必然 401。这时只能人工按 Harbor 官方方式重置后再安装。
     */
    @PostMapping("/harbor-secrets")
    @Operation(summary = "确保 Harbor 管理口令 Secret 存在（首次生成，已初始化后丢失则拒绝）",
            description = "幂等；由 platform-api 在安装/升级 Harbor 前调用")
    public ResponseData<Void> harborSecrets(@RequestBody HarborSecretsRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 已初始化的 Harbor 缺失密钥时拒绝重新生成。
        harbor.harborSecrets(request);
        return new ResponseData<>();
    }

    /**
     * 读 Harbor 的管理口令（平台侧自用）。
     *
     * <p>为什么单独开一个端点：{@code harbor} 是**组件命名空间**，不在租户分配表里 ——
     * 走通用 {@code GET /secrets/{name}}（命名空间域，要求显式 tenantId + 分配关系）会被
     * {@link ResourceAccessResolver} 拒成「管理员代操作需显式指定 tenantId」。
     * 这扇 PLATFORM 小门只回口令本身，不回整个 Secret。
     */
    @PostMapping("/harbor-admin-password")
    @Operation(summary = "读取 Harbor 管理口令（平台侧专用，只回口令）",
            description = "组件命名空间不在租户分配表里，通用 /secrets 读不到")
    public ResponseData<String> harborAdminPassword(@RequestBody HarborSecretsRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 只返回管理员口令，不返回其他 Secret 数据。
        return new ResponseData<>(harbor.harborAdminPassword(request));
    }

    /**
     * Harbor 外部 PostgreSQL / Redis 的口令 Secret（S3.6）。
     *
     * <p>口令由 platform-api 随安装请求传入；这里只写 Secret，**不进 values**。
     * 口令留空 = 沿用已有 Secret；此时 Secret 必须已存在，否则拒绝（否则 helm 会渲染出
     * 空口令或直接因 Secret 缺失失败）。
     */
    @PostMapping("/harbor-external-secrets")
    @Operation(summary = "下发 Harbor 外部数据库/Redis 口令 Secret",
            description = "幂等 SSA；口令留空 = 沿用已有 Secret，Secret 不存在则拒绝")
    public ResponseData<Void> harborExternalSecrets(
            @RequestBody HarborExternalSecretsRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 按启用情况分别写入或检查外部依赖口令。
        harbor.harborExternalSecrets(request);
        return new ResponseData<>();
    }

    /** 读取内置 Chart 的镜像及其在平台仓库中的目标地址。 */
    @PostMapping("/images")
    @Operation(summary = "内置 chart 的镜像清单",
            description = "遍历内置 chart 的 values.yaml，返回上游镜像与平台 Harbor 地址；harbor 组件除外")
    public ResponseData<List<ImageListItemDTO>> images(@RequestBody ImageRegistryQueryDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 用当前仓库地址和项目名称计算目标镜像。
        return new ResponseData<>(imageCatalog.list(
                request.getImageRegistryHost(), request.getImageRegistryProject()));
    }

    /**
     * 校验或导入 Istio 应用网关 HTTPS 证书。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/istio-https")
    @Operation(summary = "校验或导入 Istio 应用网关 HTTPS 证书")
    public ResponseData<Void> istioHttps(@RequestBody IstioHttpsRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 按本次网关配置校验现有证书或导入新证书。
        istio.istioHttps(request);
        return new ResponseData<>();
    }

    /**
     * 下发 TLS 证书 Secret（幂等 SSA）。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/tls-secret")
    @Operation(summary = "下发 TLS 证书 Secret（幂等 SSA）",
            description = "由 platform-api 在 Harbor 开 HTTPS 之前调用；证书不落 values、不进快照")
    public ResponseData<Void> tlsSecret(@RequestBody TlsSecretRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 将 TLS 证书和私钥写入指定命名空间。
        harbor.tlsSecret(request);
        return new ResponseData<>();
    }

    /**
     * 下发 Tempo 对象存储凭证 Secret。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/tempo-objstore")
    @Operation(summary = "下发 Tempo 对象存储凭证 Secret",
            description = "幂等 SSA；由 platform-api 在管理集群安装 Tempo 前调用")
    public ResponseData<Void> tempoObjstore(@RequestBody TempoObjstoreRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 将来源凭据转换为 Tempo 使用的环境变量。
        otel.tempoObjstore(request);
        return new ResponseData<>();
    }

    /**
     * ES 凭证（OTel 批次一）：将来源 Secret 的凭据写成 collector 读的
     * {@code username} / {@code password}，写到 collector 所在的命名空间。
     */
    @PostMapping("/otel-es-secret")
    @Operation(summary = "下发 collector 的 ES basic auth Secret",
            description = "幂等 SSA；由 platform-api 在打开日志采集时调用")
    public ResponseData<Void> otelEsSecret(@RequestBody OtelEsSecretRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 更新采集器凭据后按内容变化触发滚动更新。
        otel.otelEsSecret(request);
        return new ResponseData<>();
    }

    /**
     * collector gateway 的 ServiceMonitor（OTel 批次一）。CRD 不存在时返回 {@code false}（跳过），
     * 不算失败：traces 不依赖 Prometheus；没装 prometheus-operator 时不该因此让整次安装 FAILED。
     */
    @PostMapping("/otel-servicemonitor")
    @Operation(summary = "下发 collector 的 ServiceMonitor（CRD 缺失时跳过）",
            description = "幂等 SSA；由 platform-api 在 otel-operator 安装成功后调用")
    public ResponseData<Boolean> otelServiceMonitor(@RequestBody OtelServiceMonitorRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 缺少监控 CRD 时按跳过返回。
        return new ResponseData<>(otel.otelServiceMonitor(request));
    }

    /**
     * 对外入口 Gateway CR（平台安装 Istio 时下发）。
     *
     * <p>为什么由组件建：{@code istio-gateway} chart 只建 Deployment + Service；自建网关没有
     * {@code <网关名>-istio} 这个默认 Service，istiod 的 status 控制器找不到承载它的 Service，
     * 就是 {@code Programmed=False / AddressNotUsable}。组件负责建 CR 并写死
     * {@code spec.addresses = <service>.<ns>.svc.cluster.local}，把这层绑定变成组件的责任。
     *
     * <p>Istio 端口表按 targetPort 生成监听，Harbor 只维护专用 HTTPS 监听。
     * 清理要求显式空列表和组件归属，Gateway API CRD 缺失时清理幂等成功，普通下发返回 false。
     */
    @PostMapping("/external-gateway")
    @Operation(summary = "下发对外入口 Gateway CR（listeners + Service 绑定）",
            description = "按资源版本更新 Istio 端口表、合并 Harbor HTTPS 或清理所属监听。缺少 CRD 时仅清理返回 true")
    public ResponseData<Boolean> externalGateway(@RequestBody ExternalGatewayRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 根据调用方的合并标记保留其他组件的监听。
        return new ResponseData<>(istio.externalGateway(request));
    }

    /**
     * Istio Telemetry（批次二）：ingress gateway / waypoint 的链路追踪开关。
     *
     * <p>{@code enabled=false} 删除；CRD 或目标 Gateway 不存在返回 false（跳过），
     * 不把"网格还没装好"当成失败。
     */
    @PostMapping("/telemetry")
    @Operation(summary = "下发/删除 Istio Telemetry（ingress/waypoint tracing）",
            description = "幂等 SSA；enabled=false 时删除；CRD 或 Gateway 不存在时返回 false")
    public ResponseData<Boolean> otelTelemetry(@RequestBody OtelTelemetryRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        // 按开关创建或删除针对目标网关的追踪规则。
        return new ResponseData<>(otel.otelTelemetry(request));
    }

    /** 查询某条 Telemetry 是否存在及其采样率（waypoint 编辑页回填）。 */
    @GetMapping("/telemetry")
    @Operation(summary = "查询 Istio Telemetry 状态")
    public ResponseData<OtelTelemetryStateDTO> otelTelemetryState(@RequestParam String clusterId,
                                                                  @RequestParam String namespace,
                                                                  @RequestParam String name) {
        accessResolver.assertClusterAccess(clusterId);
        // 读取网关当前的追踪规则及采样率。
        return new ResponseData<>(otel.otelTelemetryState(clusterId, namespace, name));
    }
}
