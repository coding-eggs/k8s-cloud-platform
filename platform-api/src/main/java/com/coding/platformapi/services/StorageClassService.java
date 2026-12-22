package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sStorageClassClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * StorageClass 业务层：只读透传。分层约定见 docs/development/backend-layering.md。
 * <p>
 * <b>为什么本层没有租户收窄</b>：StorageClass 是集群级对象且<b>没有命名空间维度</b>，无法像 PV 那样按
 * {@code claimRef.namespace} 过滤到本租户——存储类的 name / provisioner / parameters 是整集群共享的。
 * 故访问面整体收在权限表：{@code V2026_10_07_3} 把三个端点的 code 从 {@code tenant:storageclass:*} 改为
 * {@code platform:cluster:manage}，仅平台管理员可见。这里保持纯透传，不做服务层过滤（服务层过滤无法消除
 * "看得到 name" 这件事，只是把整表读变成部分读，属伪安全）。
 */
@Service
@RequiredArgsConstructor
public class StorageClassService {

    private final K8sClient k8s;
    private final K8sPipelineClient pipeline;
    private final K8sStorageClassClient storageClassClient;
    private final AuthContext auth;
    private final PlatformTenantMapper tenants;

    /** 租户表单只需要名称。先确认当前有效分配，避免把存储参数、驱动或其他集群的配置返回给用户。 */
    public List<String> options(String tenantId, String clusterId, String namespace) {
        String selected = auth.hatTenantId();
        if (selected != null && !selected.equals(tenantId)) {
            throw new CloudPlatformException(EnumResponseType.TENANT_MISMATCH);
        }
        if ((selected == null && !auth.isPlatformSide()) || !StringUtils.hasText(tenantId)
                || !StringUtils.hasText(clusterId) || !StringUtils.hasText(namespace)
                || !tenants.hasNamespaceAccess(tenantId, clusterId, namespace)) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE);
        }
        return provisioners(clusterId).stream().map(StorageClassProvisionerDTO::getName)
                .filter(StringUtils::hasText).distinct().sorted().toList();
    }

    public List<StorageClassDTO> list(StorageClassDTO query) {
        return k8s.list(query);
    }

    /**
     * 这块存储类**真能不能在线扩容**：{@code unsupported} / {@code csi} / {@code unbacked}，
     * 读不到（存储类不存在 / 名单读不出来）返回 {@code null} —— 调用方按 fail-closed 处理。
     *
     * <p>⚠️ <b>刻意不走本类的 {@link #get}</b>：{@code /storageclasses/{name}} 的边界是 {@code PLATFORM}
     * （{@code V2026_10_07_3}），**租户一律 403** —— 而扩容恰恰是租户管理员要做的事。
     * 窄投影那条是 {@code UPSTREAM} 边界（与 {@code /nodes/addresses} 同形），走 admin client，
     * 租户调得动。2026-10-16 做扩容时踩到过这个：只有管理员能用，租户点一下 403。
     *
     * <p>（为什么不干脆在本层调 {@code k8s.get} 再自己判：那还得读 {@code CSIDriver} 名单，
     * 而那是集群级、租户 SA 更没有权限 —— 判据算一次就好，在 {@code CoreV1StorageClassOperations}。）
     */
    public String expansionOf(String clusterId, String storageClassName) {
        return pipeline.storageClassProvisioners(clusterId).stream()
                .filter(sc -> storageClassName.equals(sc.getName()))
                .map(StorageClassProvisionerDTO::getExpansion)
                .findFirst()
                .orElse(null);
    }

    /**
     * 存储类窄投影全表（name / provisioner / 扩容能力）。与 {@link #expansionOf} 同一条 UPSTREAM 路径，
     * 租户调得动；卷快照用它按 {@code provisioner == driver} 匹配快照类。
     */
    public List<StorageClassProvisionerDTO> provisioners(String clusterId) {
        return pipeline.storageClassProvisioners(clusterId);
    }

    public StorageClassDTO get(String name, String tenantId, String clusterId) {
        return k8s.get(dto(name, tenantId, clusterId));
    }

    public String yaml(String name, String tenantId, String clusterId) {
        return k8s.yaml(dto(name, tenantId, clusterId));
    }

    /**设为 / 取消集群默认存储类（管理员）。透传 k8s-server；"设时清掉其它已默认的 SC（单默认）"逻辑在 k8s-core。 */
    public StorageClassDTO setDefault(String name, boolean isDefault, String tenantId, String clusterId) {
        return storageClassClient.setDefault(name, tenantId, clusterId, isDefault);
    }

    /**查询 DTO：apiPath 内置于 DTO（集群级，无 namespace） */
    private StorageClassDTO dto(String name, String tenantId, String clusterId) {
        StorageClassDTO d = new StorageClassDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        return d;
    }
}
