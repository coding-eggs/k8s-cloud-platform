package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.common.security.AuthContext;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.util.HashMap;
import java.util.Map;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * PersistentVolume 业务层（集群级只读）+ <b>租户收窄</b>。
 *
 * <p><b>为什么需要收窄</b>：PV 是集群级对象（无 namespace），k8s-server 侧走
 * {@code AbstractClusterResourceController}，其边界只校验"集群已登记"，完全没有租户维度；而
 * {@code tenant:persistentvolume:{list,get,yaml}} 又确实绑在 tenant-admin / tenant-member 上。
 * 两者相加 = 任意租户成员可列出<b>全集群 PV</b>，含他租户 PVC 的 {@code claimRef}（namespace + name），
 * 部分 CSI 驱动的 PV annotation 还可能带凭据。故在本层按归属过滤（V2026_10_07 批次的安全修复）。
 *
 * <p>租户只看有效分配中与当前 PVC 双向绑定的 PV。平台视图保留全集群读取能力。
 */
@Service
@RequiredArgsConstructor
public class PersistentVolumeService {

    private static final YAMLMapper YAML = new YAMLMapper();
    private final K8sClient k8s;
    private final AuthContext auth;
    private final PlatformTenantNamespaceMapper allocationMapper;

    /**列出 PV：租户帽下只返回绑定到本租户有效分配的命名空间的 PV；平台管理员返回全量 */
    public List<PersistentVolumeDTO> list(PersistentVolumeDTO query) {
        List<PersistentVolumeDTO> all = k8s.list(query);
        String tenantId = auth.hatTenantId();
        if (tenantId == null) {
            return all; // base token（平台管理员）：不过滤
        }
        // 先取得当前租户在目标集群的命名空间，供筛选已绑定的候选 PV。
        Set<String> owned = ownedNamespaces(tenantId, query.getClusterId());
        // 只查询有候选 PV 的空间，每个空间最多调用一次，避免逐卷跨服务请求。
        Map<String, Map<String, PersistentVolumeClaimDTO>> cache = new HashMap<>();
        return all.stream()
                .filter(pv -> candidate(pv, owned))
                .filter(pv -> bound(pv, cache.computeIfAbsent(pv.getClaimNamespace(), ns -> {
                    HashMap<String, PersistentVolumeClaimDTO> claims = new HashMap<String, PersistentVolumeClaimDTO>();
                    // 在候选卷的声明空间内一次列出 PVC，按名称索引后再核对绑定和 UID。
                    for (PersistentVolumeClaimDTO claim : k8s.list(claimQuery(tenantId, query.getClusterId(), ns))) {
                        claims.put(claim.getName(), claim);
                    }
                    return claims;
                }).get(pv.getClaimName())))
                .toList();
    }

    /**
     * 查询 PV。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     */
    public PersistentVolumeDTO get(String name, String tenantId, String clusterId) {
        PersistentVolumeDTO pv = k8s.get(dto(name, tenantId, clusterId));
        // 在返回集群级 PV 前，按当前租户复核它所绑定的 PVC 是否仍然可见。
        assertClaimVisible(pv, clusterId);
        return pv;
    }

    /** 先校验当前 PVC，再核对 YAML 自身的 claimRef，防止读取期间同名卷被替换。 */
    public String yaml(String name, String tenantId, String clusterId) {
        PersistentVolumeDTO pv = k8s.get(dto(name, tenantId, clusterId));
        if (pv == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        // 先核对当前 PV 与所属 PVC 的双向绑定，未通过时不请求原始清单。
        assertClaimVisible(pv, clusterId);
        // 读取同一集群中的 YAML，租户视图还要用清单内的 claimRef 复核身份。
        String yaml = k8s.yaml(dto(name, tenantId, clusterId));
        if (auth.hatTenantId() != null) {
            if (!StringUtils.hasText(yaml)) {
                throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
            }
            // 两次读取间 PV 可能已按同名重建，必须复核实际返回的清单。
            JsonNode manifest = YAML.readTree(yaml);
            JsonNode ref = manifest.at("/spec/claimRef");
            if (!name.equals(manifest.at("/metadata/name").asString(""))
                    || !"Bound".equals(manifest.at("/status/phase").asString(""))
                    || !pv.getClaimUid().equals(ref.path("uid").asString(""))
                    || !pv.getClaimNamespace().equals(ref.path("namespace").asString(""))
                    || !pv.getClaimName().equals(ref.path("name").asString(""))) {
                throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
            }
        }
        return yaml;
    }

    /**
     * 归属校验：不可见时抛 {@link EnumResponseType#RESOURCE_NOT_EXIST} 而非 403——
     * 与"PV 不存在"同一响应，不泄露对象存在性（否则可逐名枚举出他租户的 PV 名单）。
     */
    private void assertClaimVisible(PersistentVolumeDTO pv, String clusterId) {
        if (pv == null) {
            return; // 不存在：保持 k8s-server 的 null 语义，由前端按空处理
        }
        String tenantId = auth.hatTenantId();
        if (tenantId == null) {
            return; // 平台管理员
        }
        String claimNs = pv.getClaimNamespace();
        // 仅对已绑定且声明属于本租户命名空间的 PV 查询实际 PVC。
        if (candidate(pv, ownedNamespaces(tenantId, clusterId))) {
            PersistentVolumeClaimDTO query = claimQuery(tenantId, clusterId, claimNs);
            query.setName(pv.getClaimName());
            // 以实时 PVC 的 UID、绑定状态和反向卷名排除同名重建或已改绑的情况。
            if (bound(pv, k8s.get(query))) {
                return;
            }
        }
        throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
    }

    private boolean candidate(PersistentVolumeDTO pv, Set<String> owned) {
        return "Bound".equals(pv.getPhase()) && StringUtils.hasText(pv.getClaimUid())
                && StringUtils.hasText(pv.getClaimName()) && pv.getClaimNamespace() != null
                && owned.contains(pv.getClaimNamespace());
    }

    /** 同名 PVC 可能已重建。除名称和空间外，还要核对 PVC 的 UID、绑定状态及其指向的 PV 名称。 */
    private boolean bound(PersistentVolumeDTO pv, PersistentVolumeClaimDTO claim) {
        return claim != null && "Bound".equals(claim.getPhase())
                && pv.getClaimUid().equals(claim.getUid()) && pv.getName().equals(claim.getVolumeName())
                && pv.getClaimName().equals(claim.getName()) && pv.getClaimNamespace().equals(claim.getNamespace());
    }

    private PersistentVolumeClaimDTO claimQuery(String tenantId, String clusterId, String namespace) {
        PersistentVolumeClaimDTO query = new PersistentVolumeClaimDTO();
        query.setTenantId(tenantId);
        query.setClusterId(clusterId);
        query.setNamespace(namespace);
        return query;
    }

    /**本租户在指定集群的有效分配的命名空间集合；clusterId 缺失时返回空集（fail-closed，避免跨集群放行） */
    private Set<String> ownedNamespaces(String tenantId, String clusterId) {
        if (!StringUtils.hasText(clusterId)) {
            return Set.of();
        }
        Set<String> owned = new HashSet<>();
        for (PlatformTenantNamespace a : allocationMapper.listByTenantAndCluster(tenantId, clusterId)) {
            if (clusterId.equals(a.getClusterId())) {
                owned.add(a.getNamespace());
            }
        }
        return owned;
    }

    /**查询 DTO：apiPath 内置于 DTO（集群级，无 namespace） */
    private PersistentVolumeDTO dto(String name, String tenantId, String clusterId) {
        PersistentVolumeDTO d = new PersistentVolumeDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        return d;
    }
}
