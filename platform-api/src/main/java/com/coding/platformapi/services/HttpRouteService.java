package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.HttpRouteDTO;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * HTTPRoute 业务层：创建与更新先校验控制器可用性，再由 {@link K8sClient} 下发
 * （docs/development/backend-layering.md §1.2）。
 * <p>rules/matches/filters/backendRefs 的未建模子字段保全在 k8s-core 的
 * {@code HttpRouteConverter.convertForUpdate}（fetch-overlay），本层不参与。
 */
@Service
@RequiredArgsConstructor
public class HttpRouteService {

    private final K8sClient k8s;
    private final GatewayFeatureGuard gatewayGuard;

    /** 列出 HTTPRoute。 */
    public List<HttpRouteDTO> list(HttpRouteDTO query) {
        return k8s.list(query);
    }

    /**
     * 查询 HTTPRoute。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public HttpRouteDTO get(String name, String tenantId, String clusterId, String namespace) {
        return k8s.get(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 HTTPRoute YAML（只读全保真，未建模 filter/match 的逃生舱）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /** 创建 HTTPRoute。 */
    public HttpRouteDTO create(HttpRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.create(body);
    }

    /** 更新 HTTPRoute。 */
    public HttpRouteDTO update(HttpRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.update(body);
    }

    /**
     * 删除 HTTPRoute。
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
    private HttpRouteDTO dto(String name, String tenantId, String clusterId, String namespace) {
        HttpRouteDTO d = new HttpRouteDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

}
