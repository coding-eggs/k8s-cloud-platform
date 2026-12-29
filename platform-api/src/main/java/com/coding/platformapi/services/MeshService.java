package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.k8s.dto.MeshStatusDTO;
import com.coding.common.models.k8s.dto.ParentGatewayRefDTO;
import com.coding.common.models.k8s.dto.WaypointRefDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sMeshClient;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.WaypointTracingRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 服务网格业务层：GatewayClass CRUD（平台管理面）+ 租户只读引用投影 + 网格状态探测。
 * <p>分层约定见 docs/development/backend-layering.md。
 *
 * <h2>两条通路，两种授权面</h2>
 * <ul>
 *   <li>{@code list/get/yaml/create/update/delete} —— 平台管理面（权限码 {@code platform:cluster:manage}）。
 *       GatewayClass 是集群级基础设施（controllerName 决定谁接管流量），按租户域开放没有意义。</li>
 *   <li>{@link #gatewayClassRefs} —— <b>窄投影只读</b>，当前集群有有效分配的租户和平台可读。租户在 Gateway 编辑器里要选
 *       {@code gatewayClassName}，需要的是"有哪些 class、各自谁实现"，<b>不是</b>整张 GatewayClass 表。
 *       按 frontend-permission-conventions.md §5：页面需要什么数据就开一个与那份数据同粒度的端点，
 *       不要"先借一个权限更高的端点再用前端门控兜住"。</li>
 * </ul>
 *
 * <h2>mesh-status 的来源（S1.2 收口后）</h2>
 * 组件布尔 {@code hasIstio} / {@code istioAmbient} 从 {@link ClusterComponentService} 的组件清单派生
 * （前者展示安装情况，后者要求控制面和 Ambient 数据面可用）；{@code hasGatewayApi} 与
 * {@code gatewayApiVersions} 都来自 {@code k8s_cluster.capability} 列。
 * <p>Gateway API 已并入 {@code istio} 组件（2026-10-19）：安装契约里包含 Gateway API CRD
 * （release {@code platform-gateway-api}），但 Istio 的探测判据只认 istiod —— 多判据是 ANY-命中，
 * CRD 还在而 istiod 没了时会被误判成「已安装」。是否可用由 capability 的 group 版本回答。
 * <p>{@code istioAmbient} 还要确认 CNI 与 ztunnel 探测通过，不能只看 istiod。
 * <p>收口前这三条有两个来源（capability 列 + ztunnel 活探），与 CI / 网络 / HPA 四处各判一次。
 * 现在派生实现只有 {@link ClusterComponentService} 一份，本层只做投影。
 * <p><b>对外 shape 不变</b>：{@code MeshStatusDTO} 仍是四个字段，前端零改动；变的只是这四个字段在
 * 后端由谁拼起来。
 * <p>未探测（组件全 UNKNOWN）→ 三个布尔全 false，与既有「未探测」的渲染一致 —— DTO 只有布尔，
 * 这里不给"不知道"留位置，但也不把它说成"没装"（前端按全 false 显示未探测/未安装）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MeshService {

    private final K8sMeshClient k8s;
    /** 组件状态的唯一派生实现（S1.2 起三个布尔都读它） */
    private final ClusterComponentService componentService;
    /** capability 列的派生判据（只用于 gatewayApiVersions） */
    private final ClusterCapabilityService capabilityService;
    /** 组件安装侧：waypoint tracing 要读 OTel 的采样率快照 */
    private final ComponentInstallService installService;
    /** Telemetry CR 的下发/查询走组件安装的 k8s-server 端点 */
    private final K8sComponentClient componentClient;
    private final GatewayFeatureGuard gatewayGuard;
    private final AuthContext auth;
    private final PlatformTenantMapper tenants;

    // ==================== GatewayClass CRUD（平台管理面） ====================

    /** 列出 GatewayClass（body 传 clusterId/labelSelector）。 */
    public List<GatewayClassDTO> listGatewayClasses(GatewayClassDTO query) {
        gatewayGuard.requireApi(query.getClusterId());
        return k8s.listGatewayClasses(query);
    }

    /**
     * 查询 GatewayClass。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public GatewayClassDTO getGatewayClass(String clusterId, String name) {
        gatewayGuard.requireApi(clusterId);
        return k8s.getGatewayClass(clusterId, name);
    }

    /**
     * 查询 GatewayClass YAML（只读全保真）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public String gatewayClassYaml(String clusterId, String name) {
        gatewayGuard.requireApi(clusterId);
        return k8s.gatewayClassYaml(clusterId, name);
    }

    /** 创建 GatewayClass。 */
    public GatewayClassDTO createGatewayClass(GatewayClassDTO body) {
        gatewayGuard.requireClass(body);
        return k8s.createGatewayClass(body);
    }

    /** 更新 GatewayClass。 */
    public GatewayClassDTO updateGatewayClass(GatewayClassDTO body) {
        gatewayGuard.requireClass(body);
        return k8s.updateGatewayClass(body);
    }

    /**
     * 删除 GatewayClass（被 Gateway 引用时由控制器拒绝，平台不做前置守卫）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public void deleteGatewayClass(String clusterId, String name) {
        k8s.deleteGatewayClass(clusterId, name);
    }

    // ==================== 租户只读引用（窄投影） ====================

    /**
     * GatewayClass 引用候选：只回 {@code name} / {@code controllerName} / {@code description} 三个字段。
     * <p>供 Gateway 编辑器选 {@code gatewayClassName}。剥掉 {@code parametersRef}、{@code conditions}
     * 与 metadata —— 它们对"选哪个 class"无用，却是唯一可能带实现私有配置引用的部分。
     *
     * @param clusterId 目标集群标识
     * @return 可供引用的 GatewayClass 列表
     * @throws CloudPlatformException 当前身份无权访问集群或集群未探测到 Gateway API
     */
    public List<GatewayClassDTO> gatewayClassRefs(String clusterId) {
        // 进入租户视图后必须有目标集群的有效分配，检查通过后才能查询集群能力。
        String tenant = auth.hatTenantId();
        if (tenant == null ? !auth.isPlatformSide() : !tenants.hasClusterAccess(tenant, clusterId)) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE);
        }
        gatewayGuard.requireApi(clusterId);
        return k8s.gatewayClassRefs(clusterId);
    }

    // ==================== 网格状态 ====================

    /**
     * 服务网格状态（istio / ambient / Gateway API + versions）—— 三布尔从组件清单派生，见类注释。
     *
     * <p>⚠️ 两个刻意的语义（评审 2026-10-17 修正）：
     * <ul>
     *   <li><b>「装了但不健康」仍算装了</b> —— 横幅问的是数据面形态（ambient / sidecar），
     *       可用性由 flags（{@code ambient-mesh} / {@code service-mesh}）回答。把 UNHEALTHY 判成
     *       "没装"会让 istiod 重启时横幅写「Istio 未安装」。</li>
     *   <li><b>「不知道」（UNKNOWN）退回 capability 快照</b> —— 快照读 DB，集群断开也照常可用。
     *       不退回就会在集群不可达时说「Istio 未安装」—— 正是本仓反复修过的那个坑。</li>
     * </ul>
     * <p>{@code istioAmbient} 没有快照可退（capability 列不回答 ztunnel），UNKNOWN 按 false ——
     * 与改造前的活探测失败同一行为；它跟随 {@code istio} 组件判定。
     * <p>异常不会从这里逃出去：{@link ClusterComponentService#status} 把探测失败
     * 转成 {@code UNKNOWN}，不抛。
     */
    public MeshStatusDTO meshStatus(String clusterId) {
        List<ComponentStatusDTO> components = componentService.status(clusterId);
        List<String> gatewayVersions =
                capabilityService.versionsOf(clusterId, ClusterCapabilityService.GATEWAY_API_GROUP);

        MeshStatusDTO dto = new MeshStatusDTO();
        // Gateway API 已并入 istio 组件（2026-10-19），不再有独立的组件行可查；
        // 直接看 API group 版本 —— 这就是 CRD 是否可用的唯一事实。
        dto.setHasGatewayApi(!gatewayVersions.isEmpty());
        dto.setHasIstio(installed(components, "istio")
                || (unknown(components, "istio") && capabilityService.hasIstio(clusterId)));
        dto.setGatewayApiVersions(gatewayVersions);
        dto.setIstioAmbient(components.stream().anyMatch(s -> "istio".equals(s.getCode())
                && ClusterComponentService.canServe(s)
                && (s.getFeatureBlocks() == null || !s.getFeatureBlocks().containsKey(ComponentFeatureGuard.AMBIENT_MESH))));
        return dto;
    }

    /** 装了（健康与否都算）—— 与"可用"是两件事 */
    private static boolean installed(List<ComponentStatusDTO> components, String code) {
        return components.stream().anyMatch(s -> code.equals(s.getCode())
                && (ClusterComponentService.HEALTHY.equals(s.getState())
                    || ClusterComponentService.UNHEALTHY.equals(s.getState())));
    }

    /** 没有任何答案（探测失败 / 未探测 / 清单里没这一条） */
    private static boolean unknown(List<ComponentStatusDTO> components, String code) {
        return components.stream().noneMatch(s -> code.equals(s.getCode())
                && (ClusterComponentService.HEALTHY.equals(s.getState())
                    || ClusterComponentService.UNHEALTHY.equals(s.getState())
                    || ClusterComponentService.NOT_INSTALLED.equals(s.getState())));
    }

    // ==================== waypoint 候选（平台侧读，供命名空间编辑器） ====================

    /**
     * 某命名空间内的 waypoint 引用（名字 + 处理哪类流量，升序），供「命名空间编辑」的
     * {@code istio.io/use-waypoint} 下拉。数量不设上限（2026-10-09 起取消「每 ns 至多一个」）。
     *
     * <p>三点刻意的取舍：
     * <ul>
     *   <li><b>走平台侧端点</b>：命名空间是平台侧资源，而 Gateway 是租户域资源 —— 平台管理员没有租户
     *       上下文，走不了租户的 {@code /gateways/list}。故经 {@code /mesh/gateways}（PLATFORM 边界、
     *       admin client）读。</li>
     *   <li><b>判定与投影留在本层</b>：k8s-server 只回该命名空间的全部 Gateway，"是不是 waypoint""处理
     *       哪类流量"都用 {@link GatewayService#waypointRefsOf} —— 判定口径只能有一处，否则两跳迟早漂移。</li>
     *   <li><b>必须带类型</b>：命名空间级 {@code use-waypoint} 只能指向能处理服务流量的 waypoint
     *       （{@code service} / {@code all}），否则 istio 静默放行、L7 策略不生效。选择器要按类型过滤，
     *       所以这里回的不只是名字（见 {@link WaypointRefDTO}）。</li>
     * </ul>
     */
    public List<WaypointRefDTO> waypointCandidates(String clusterId, String namespace) {
        // 从指定命名空间的 Gateway 中筛出 waypoint，保留可承载的流量类型供选择器过滤。
        return GatewayService.waypointRefsOf(k8s.namespaceGateways(clusterId, namespace));
    }

    /**
     * 路由父引用候选（spec §5.3）：调用方所在命名空间 + 平台网关白名单，窄投影。
     *
     * <p><b>租户可调</b> —— 这是它存在的全部理由。白名单与"只回四个字段"都在 k8s-server 侧写死，
     * 这里只是透传，不加工（加工会形成第二份口径）。
     */
    public List<ParentGatewayRefDTO> parentGateways(String tenantId, String clusterId,
                                                    String namespace, String targetNamespace) {
        return k8s.parentGateways(tenantId, clusterId, namespace, targetNamespace);
    }

    // ==================== waypoint 链路追踪（批次二） ====================

    private static final String TELEMETRY_PREFIX = "platform-tracing-";

    /**
     * 组装指定 waypoint 的查询条件并读取链路追踪状态。
     *
     * @param tenantId 租户标识
     * @param clusterId 集群标识
     * @param namespace waypoint 所在命名空间
     * @param gatewayName 网关名称
     * @return 对应 Telemetry 是否启用
     */
    public boolean waypointTracing(String tenantId, String clusterId, String namespace, String gatewayName) {
        WaypointTracingRequest req = new WaypointTracingRequest();
        req.setTenantId(tenantId);
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        req.setGatewayName(gatewayName);
        return waypointTracing(req);
    }

    /** 该 waypoint 是否已有 Telemetry（编辑页回填用） */
    public boolean waypointTracing(WaypointTracingRequest req) {
        requireTracingTarget(req);
        // 按网关名称推导对应的 Telemetry 资源名，查询其实际启用状态。
        return componentClient.otelTelemetryState(req.getClusterId(), req.getNamespace(),
                telemetryName(req.getGatewayName())).isEnabled();
    }

    /** 开/关该 waypoint 的 Telemetry；采样率取 OTel 组件上次成功快照（缺省 10） */
    public boolean setWaypointTracing(WaypointTracingRequest req) {
        requireTracingTarget(req);
        if (req.isEnabled()) {
            // 仅开启时检查网格、采集和 Gateway API 能力，关闭不依赖这些检查。
            gatewayGuard.requireTracing(req.getClusterId());
        }
        // 开启时读取组件采样率，关闭时传零并跳过安装配置查询。
        int sampling = req.isEnabled() ? installService.otelSamplingPercentage(req.getClusterId()) : 0;
        // 同时传入派生的 Telemetry 名称和原网关名，确保读写定位到同一份追踪配置。
        return componentClient.applyOtelTelemetry(req.getClusterId(), req.getNamespace(),
                telemetryName(req.getGatewayName()), req.getGatewayName(), sampling, req.isEnabled());
    }

    private static void requireTracingTarget(WaypointTracingRequest req) {
        if (req == null || !StringUtils.hasText(req.getClusterId())
                || !StringUtils.hasText(req.getNamespace()) || !StringUtils.hasText(req.getGatewayName())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "clusterId / namespace / gatewayName 不能为空");
        }
    }

    static String telemetryName(String gatewayName) {
        String name = TELEMETRY_PREFIX + gatewayName;
        return name.length() <= 63 ? name : name.substring(0, 63);
    }
}
