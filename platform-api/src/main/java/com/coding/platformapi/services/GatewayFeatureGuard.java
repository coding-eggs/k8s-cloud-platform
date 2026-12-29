package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.BaseResources;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.k8s.dto.GatewayDTO;
import com.coding.common.models.k8s.dto.ParentRefDTO;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sMeshClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.stream.Collectors;

/** 平台管理的网关和路由需要 Istio 和 Gateway API。保留显式使用其他控制器的入口。 */
@Service
@RequiredArgsConstructor
public class GatewayFeatureGuard {

    private final ComponentFeatureGuard features;
    private final ClusterCapabilityService capabilities;
    private final K8sMeshClient mesh;
    private final K8sClient k8s;

    /** 校验网关类的功能前提。 */
    public void requireClass(GatewayClassDTO body) {
        requireRoutes(body.getClusterId(), "保存 GatewayClass", () -> external(body));
    }

    /** 校验网关操作的组件依赖。 */
    public void requireGateway(GatewayDTO body) {
        String id = body.getClusterId();
        if (GatewayService.isWaypointGateway(body)) {
            features.require(id, ComponentFeatureGuard.AMBIENT_MESH, "保存 Waypoint");
            requireApi(id);
            return;
        }
        requireRoutes(id, "保存 Gateway", () -> StringUtils.hasText(body.getGatewayClassName())
                && externalClasses(id).contains(body.getGatewayClassName()));
    }

    /** 根据路由及其父级引用检查依赖条件。 */
    public void requireRoute(BaseResources body, List<ParentRefDTO> parents) {
        // 仅在常规路由能力检查不通过时，再根据父引用判断是否使用独立控制器。
        requireRoutes(body.getClusterId(), "保存路由", () -> usesExternalGateways(body, parents));
    }

    /**
     * 校验链路追踪功能的使用条件。
     *
     * @param clusterId 目标集群标识
     */
    public void requireTracing(String clusterId) {
        // 先确认集群支持 Waypoint 所需的网格能力。
        features.require(clusterId, ComponentFeatureGuard.AMBIENT_MESH, "开启 Waypoint 链路追踪");
        // 追踪数据还依赖观测采集组件，网格可用时仍需单独校验。
        features.require(clusterId, ComponentFeatureGuard.OTEL_COLLECTION, "开启 Waypoint 链路追踪");
        // 最后核对集群实际提供 Gateway API，缺少版本信息时拒绝启用。
        requireApi(clusterId);
    }

    /** GatewayClass 读取仅依赖 Gateway API，独立控制器不要求安装 Istio。 */
    void requireApi(String clusterId) {
        if (capabilities.versionsOf(clusterId, ClusterCapabilityService.GATEWAY_API_GROUP).isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "未探测到 Gateway API，请检查集群的 Gateway API 安装状态并刷新能力");
        }
    }

    // 常规平台入口不额外列出集群资源。只有 Istio 不可用时才核实外部控制器。
    private void requireRoutes(String id, String action, BooleanSupplier external) {
        // 外部控制器也必须通过 Gateway API 检查。只有路由能力返回“不支持”时才尝试判定是否豁免。
        requireApi(id);
        try {
            features.require(id, "routes", action);
        } catch (CloudPlatformException unavailable) {
            if (!EnumResponseType.OPERATION_NOT_SUPPORTED.getCode().equals(unavailable.getCode())) {
                throw unavailable;
            }
            try {
                if (external.getAsBoolean()) {
                    return;
                }
            } catch (RuntimeException lookupFailure) {
                // 不能确认是独立控制器时不豁免，也不让候选查询异常覆盖实际门禁原因。
                unavailable.addSuppressed(lookupFailure);
            }
            throw unavailable;
        }
    }

    private static boolean external(GatewayClassDTO gatewayClass) {
        String controller = gatewayClass.getControllerName();
        return StringUtils.hasText(controller) && controller.contains("/")
                && !controller.trim().startsWith("istio.io/");
    }

    private Set<String> externalClasses(String id) {
        return mesh.gatewayClassRefs(id).stream().filter(GatewayFeatureGuard::external)
                .map(GatewayClassDTO::getName).collect(Collectors.toSet());
    }

    // 只能用当前租户本命名空间真实存在的 Gateway 证明路由独立于 Istio。
    // Service、平台跨空间网关以及混合父引用仍需平台网格能力。
    private boolean usesExternalGateways(BaseResources body, List<ParentRefDTO> parents) {
        if (parents == null || parents.isEmpty() || !StringUtils.hasText(body.getNamespace())) {
            return false;
        }
        for (ParentRefDTO parent : parents) {
            if (parent == null || !StringUtils.hasText(parent.getName())
                    || (parent.getGroup() != null && !ClusterCapabilityService.GATEWAY_API_GROUP.equals(parent.getGroup()))
                    || (parent.getKind() != null && !"Gateway".equals(parent.getKind()))
                    || (StringUtils.hasText(parent.getNamespace()) && !body.getNamespace().equals(parent.getNamespace()))) {
                return false;
            }
        }
        Set<String> classes = externalClasses(body.getClusterId());
        if (classes.isEmpty()) {
            return false;
        }
        GatewayDTO query = new GatewayDTO();
        query.setClusterId(body.getClusterId());
        query.setTenantId(body.getTenantId());
        query.setNamespace(body.getNamespace());
        Set<String> names = k8s.list(query).stream()
                .filter(g -> !GatewayService.isWaypointGateway(g) && classes.contains(g.getGatewayClassName()))
                .map(GatewayDTO::getName).collect(Collectors.toSet());
        return parents.stream().allMatch(p -> names.contains(p.getName()));
    }
}
