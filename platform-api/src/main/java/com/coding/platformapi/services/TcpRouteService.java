package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.TcpRouteDTO;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * TCPRoute 业务层：创建与更新先校验控制器可用性，再由 {@link K8sClient} 下发
 * （docs/development/backend-layering.md §1.2）。
 * <p>spec 级未建模键（如 v1.6 的 {@code useDefaultGateways}）的保全在 k8s-core 的
 * {@code TcpRouteConverter.convertForUpdate}（fetch-overlay），本层不参与。
 */
@Service
@RequiredArgsConstructor
public class TcpRouteService {

    private final K8sClient k8s;
    private final GatewayFeatureGuard gatewayGuard;

    /** 列出 TCPRoute。 */
    public List<TcpRouteDTO> list(TcpRouteDTO query) {
        return k8s.list(query);
    }

    /**
     * 查询 TCPRoute。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public TcpRouteDTO get(String name, String tenantId, String clusterId, String namespace) {
        return k8s.get(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 TCPRoute YAML（只读全保真）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /** 创建 TCPRoute。 */
    public TcpRouteDTO create(TcpRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.create(body);
    }

    /** 更新 TCPRoute。 */
    public TcpRouteDTO update(TcpRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.update(body);
    }

    /**
     * 删除 TCPRoute。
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
    private TcpRouteDTO dto(String name, String tenantId, String clusterId, String namespace) {
        TcpRouteDTO d = new TcpRouteDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

}
