package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * Secret 业务层：目前无业务规则，纯组装 DTO 后经 {@link K8sClient} 透传 k8s-server。
 * 分层约定见 docs/development/backend-layering.md。
 */
@Service
@RequiredArgsConstructor
public class SecretService {

    private final K8sClient k8s;

    /** 列出 Secret。 */
    public List<SecretDTO> list(SecretDTO query) {
        return k8s.list(query);
    }

    /**
     * 查询 Secret。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public SecretDTO get(String name, String tenantId, String clusterId, String namespace) {
        return k8s.get(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 查看业务 Secret 原值。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public SecretDTO reveal(String name, String tenantId, String clusterId, String namespace) {
        // 查看原值走独立的明文读取接口，仍使用请求的租户、集群和命名空间范围。
        return k8s.revealSecret(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 Secret YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /** 创建 Secret。 */
    public SecretDTO create(SecretDTO body) {
        return k8s.create(body);
    }

    /** 更新 Secret。 */
    public SecretDTO update(SecretDTO body) {
        return k8s.update(body);
    }

    /**
     * 删除 Secret。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void delete(String name, String tenantId, String clusterId, String namespace) {
        k8s.delete(dto(name, tenantId, clusterId, namespace));
    }

    /**查询 DTO：apiPath 内置于 DTO */
    private SecretDTO dto(String name, String tenantId, String clusterId, String namespace) {
        SecretDTO d = new SecretDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }
}
