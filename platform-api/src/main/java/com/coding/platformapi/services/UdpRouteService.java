package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.UdpRouteDTO;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * UDPRoute 业务层：创建与更新先校验控制器可用性，再由 {@link K8sClient} 下发
 * （docs/development/backend-layering.md §1.2）。
 * <p>spec 级未建模键（如 v1.6 的 {@code useDefaultGateways}）的保全在 k8s-core 的
 * {@code UdpRouteConverter.convertForUpdate}（fetch-overlay），本层不参与。
 */
@Service
@RequiredArgsConstructor
public class UdpRouteService {

    private final K8sClient k8s;
    private final GatewayFeatureGuard gatewayGuard;

    /** 列出 UDPRoute。 */
    public List<UdpRouteDTO> list(UdpRouteDTO query) {
        return k8s.list(query);
    }

    /**
     * 查询 UDPRoute。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public UdpRouteDTO get(String name, String tenantId, String clusterId, String namespace) {
        return k8s.get(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 UDPRoute YAML（只读全保真）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /** 创建 UDPRoute。 */
    public UdpRouteDTO create(UdpRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.create(body);
    }

    /** 更新 UDPRoute。 */
    public UdpRouteDTO update(UdpRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.update(body);
    }

    /**
     * 删除 UDPRoute。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void delete(String name, String tenantId, String clusterId, String namespace) {
        k8s.delete(dto(name, tenantId, clusterId, namespace));
    }

    /** 查询 DTO：apiPath 内置于 DTO */
    private UdpRouteDTO dto(String name, String tenantId, String clusterId, String namespace) {
        UdpRouteDTO d = new UdpRouteDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

}
