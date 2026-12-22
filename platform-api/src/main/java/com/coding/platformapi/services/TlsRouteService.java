package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.TlsRouteDTO;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * TLSRoute 业务层：创建与更新先校验控制器可用性，再由 {@link K8sClient} 下发
 * （docs/development/backend-layering.md §1.2）。
 * <p>spec 级未建模键（如 v1.6 的 {@code useDefaultGateways}）的保全在 k8s-core 的
 * {@code TlsRouteConverter.convertForUpdate}（fetch-overlay），本层不参与。
 */
@Service
@RequiredArgsConstructor
public class TlsRouteService {

    private final K8sClient k8s;
    private final GatewayFeatureGuard gatewayGuard;

    public List<TlsRouteDTO> list(TlsRouteDTO query) {
        return k8s.list(query);
    }

    public TlsRouteDTO get(String name, String tenantId, String clusterId, String namespace) {
        return k8s.get(dto(name, tenantId, clusterId, namespace));
    }

    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    public TlsRouteDTO create(TlsRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.create(body);
    }

    public TlsRouteDTO update(TlsRouteDTO body) {
        gatewayGuard.requireRoute(body, body.getParentRefs());
        return k8s.update(body);
    }

    public void delete(String name, String tenantId, String clusterId, String namespace) {
        k8s.delete(dto(name, tenantId, clusterId, namespace));
    }

    /** 查询 DTO：apiPath 内置于 DTO */
    private TlsRouteDTO dto(String name, String tenantId, String clusterId, String namespace) {
        TlsRouteDTO d = new TlsRouteDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

}
