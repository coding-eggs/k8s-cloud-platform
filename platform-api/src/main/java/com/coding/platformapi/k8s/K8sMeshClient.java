package com.coding.platformapi.k8s;

import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.common.models.k8s.dto.GatewayDTO;
import com.coding.common.models.k8s.dto.ParentGatewayRefDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * k8s-server 服务网格 client（{@code /gatewayclasses/**} + {@code /mesh/**}）：一方法一端点，纯传输零业务。
 * <p>降级与编排在 {@code MeshService}。
 * <p><b>为什么 GatewayClass 独立成 client 而不并入 {@link K8sClient} 的六操作</b>：GatewayClass 是集群级
 * 资源，{@link K8sClient} 的 query 拼装按"命名空间域"设计（create/update 的 namespace 在 body），
 * 而集群级端点只有 clusterId。Calico 一族（{@code K8sCalicoClient}）同理。
 * <p>命名空间级的 Gateway / HTTPRoute <b>不在这里</b> —— 它们是标准六操作形态，走 {@link K8sClient}。
 */
@Component
@RequiredArgsConstructor
public class K8sMeshClient {

    private final K8sServerGateway gateway;

    // ==================== GatewayClass（/gatewayclasses，集群级 CRUD） ====================

    /** 仅返回编辑器候选，不调用平台管理接口。 */
    public List<GatewayClassDTO> gatewayClassRefs(String clusterId) {
        return gateway.exchange(HttpMethod.POST, "/gatewayclasses/refs", queryOf(clusterId), null,
                gateway.listResponseType(GatewayClassDTO.class));
    }

    /**列出 GatewayClass：POST /gatewayclasses/list（clusterId/labelSelector 在 body） */
    public List<GatewayClassDTO> listGatewayClasses(GatewayClassDTO query) {
        return gateway.exchange(HttpMethod.POST, "/gatewayclasses/list", null, query,
                gateway.listResponseType(GatewayClassDTO.class));
    }

    /**查询单个 GatewayClass：GET /gatewayclasses/{name}?clusterId */
    public GatewayClassDTO getGatewayClass(String clusterId, String name) {
        return gateway.exchange(HttpMethod.GET, "/gatewayclasses/" + name, queryOf(clusterId), null,
                gateway.responseType(GatewayClassDTO.class));
    }

    /**查询 GatewayClass YAML（只读）：GET /gatewayclasses/{name}/yaml?clusterId */
    public String gatewayClassYaml(String clusterId, String name) {
        return gateway.exchange(HttpMethod.GET, "/gatewayclasses/" + name + "/yaml", queryOf(clusterId), null,
                gateway.responseType(String.class));
    }

    /**创建 GatewayClass：POST /gatewayclasses?clusterId */
    public GatewayClassDTO createGatewayClass(GatewayClassDTO dto) {
        return gateway.exchange(HttpMethod.POST, "/gatewayclasses", queryOf(dto.getClusterId()), dto,
                gateway.responseType(GatewayClassDTO.class));
    }

    /**更新 GatewayClass：PUT /gatewayclasses/{name}?clusterId */
    public GatewayClassDTO updateGatewayClass(GatewayClassDTO dto) {
        return gateway.exchange(HttpMethod.PUT, "/gatewayclasses/" + dto.getName(), queryOf(dto.getClusterId()), dto,
                gateway.responseType(GatewayClassDTO.class));
    }

    /**删除 GatewayClass：DELETE /gatewayclasses/{name}?clusterId */
    public void deleteGatewayClass(String clusterId, String name) {
        gateway.exchange(HttpMethod.DELETE, "/gatewayclasses/" + name, queryOf(clusterId), null,
                gateway.responseType(Void.class));
    }

    /**
     * 命名空间内 Gateway 列表（平台侧读）：POST /mesh/gateways?clusterId&namespace。
     * <p>供命名空间编辑器的 waypoint 候选 —— 命名空间是平台侧资源，而 Gateway 是租户域资源，
     * 平台管理员没有租户上下文，走不了 {@code /gateways}。
     */
    public List<GatewayDTO> namespaceGateways(String clusterId, String namespace) {
        Map<String, String> params = new LinkedHashMap<>(queryOf(clusterId));
        params.put("namespace", namespace);
        return gateway.exchange(HttpMethod.POST, "/mesh/gateways", params, null,
                gateway.listResponseType(GatewayDTO.class));
    }

    /**
     * 查询路由可引用的父网关，仅返回候选列表需要的字段。
     *
     * <p>执行面先校验路由所在空间，再判断是否能读取目标空间。租户可查询同一空间、平台网关白名单中的空间及自己有权访问的其他空间。
     *
     * @param tenantId 路由所属租户标识，管理员代操作时可省略
     * @param clusterId 路由和候选网关所在的集群标识
     * @param namespace 路由所在的命名空间，用于核对访问权限
     * @param targetNamespace 父引用指向的命名空间，留空时使用路由所在的命名空间
     */
    public List<ParentGatewayRefDTO> parentGateways(String tenantId, String clusterId,
                                                    String namespace, String targetNamespace) {
        Map<String, String> params = new LinkedHashMap<>(queryOf(clusterId));
        params.put("namespace", namespace);
        if (targetNamespace != null && !targetNamespace.isBlank()) {
            params.put("targetNamespace", targetNamespace);
        }
        if (tenantId != null && !tenantId.isBlank()) {
            params.put("tenantId", tenantId);
        }
        return gateway.exchange(HttpMethod.POST, "/parent-gateways", params, null,
                gateway.listResponseType(ParentGatewayRefDTO.class));
    }

    private Map<String, String> queryOf(String clusterId) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("clusterId", clusterId);
        return params;
    }

}
