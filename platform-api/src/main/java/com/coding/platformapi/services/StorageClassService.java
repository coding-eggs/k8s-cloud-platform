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
import com.coding.platformapi.models.ComponentFlagDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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
    private final ClusterComponentService components;

    /**
     * 存储类名称、默认标记及不可用信息。
     *
     * @param name 存储类名称
     * @param isDefault 是否为默认存储类
     * @param unavailableReason 不可用原因
     * @param warning 存储类检查警告
     */
    public record Option(String name, boolean isDefault, String unavailableReason, String warning) {
        /**
         * 构建不带降级提醒的存储类选项。默认标记与不可用原因分别保留。
         *
         * @param name 存储类名称
         * @param isDefault 是否为默认存储类
         * @param unavailableReason 阻止选择该存储类的原因，无阻断项时为空
         */
        public Option(String name, boolean isDefault, String unavailableReason) {
            this(name, isDefault, unavailableReason, null);
        }
    }

    /** 租户表单只需要名称。先确认当前有效分配，避免把存储参数、驱动或其他集群的配置返回给用户。 */
    public List<String> options(String tenantId, String clusterId, String namespace) {
        return availability(tenantId, clusterId, namespace).stream().map(Option::name).distinct().sorted().toList();
    }

    /**
     * 查询存储类可用情况。
     *
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public List<Option> availability(String tenantId, String clusterId, String namespace) {
        String selected = auth.hatTenantId();
        if (selected != null && !selected.equals(tenantId)) {
            throw new CloudPlatformException(EnumResponseType.TENANT_MISMATCH);
        }
        // 核对目标租户、集群和命名空间的访问关系，不以请求中给出的名称作为授权依据。
        if ((selected == null && !auth.isPlatformSide()) || !StringUtils.hasText(tenantId)
                || !StringUtils.hasText(clusterId) || !StringUtils.hasText(namespace)
                || !tenants.hasNamespaceAccess(tenantId, clusterId, namespace)) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE);
        }
        return provisioners(clusterId).stream().filter(sc -> StringUtils.hasText(sc.getName()))
                .map(sc -> new Option(sc.getName(), Boolean.TRUE.equals(sc.getIsDefault()), sc.getUnavailableReason(), sc.getWarning()))
                .sorted(Comparator.comparing(Option::name)).toList();
    }

    /** 列出 StorageClass。 */
    public List<StorageClassDTO> list(StorageClassDTO query) {
        List<StorageClassDTO> rows = k8s.list(query);
        Map<String, ComponentFlagDTO> flags =
                flagsFor(query.getClusterId(), rows.stream().map(StorageClassDTO::getProvisioner).toList());
        rows.forEach(sc -> {
            sc.setUnavailableReason(reason(sc.getProvisioner(), sc.getUnavailableReason(), flags));
            sc.setWarning(sc.getUnavailableReason() == null ? warning(sc.getProvisioner(), sc.getWarning(), flags) : null);
        });
        return rows;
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
        return provisioners(clusterId).stream()
                .filter(sc -> storageClassName.equals(sc.getName()))
                .peek(sc -> check(sc, "扩容"))
                .map(StorageClassProvisionerDTO::getExpansion)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);
    }

    /**
     * 存储类窄投影全表（name / provisioner / 扩容能力）。与 {@link #expansionOf} 同一条 UPSTREAM 路径，
     * 租户调得动；卷快照用它按 {@code provisioner == driver} 匹配快照类。
     */
    public List<StorageClassProvisionerDTO> provisioners(String clusterId) {
        List<StorageClassProvisionerDTO> rows = pipeline.storageClassProvisioners(clusterId);
        Map<String, ComponentFlagDTO> flags =
                flagsFor(clusterId, rows.stream().map(StorageClassProvisionerDTO::getProvisioner).toList());
        rows.forEach(sc -> {
            sc.setUnavailableReason(reason(sc.getProvisioner(), sc.getUnavailableReason(), flags));
            sc.setWarning(sc.getUnavailableReason() == null ? warning(sc.getProvisioner(), sc.getWarning(), flags) : null);
        });
        return rows;
    }

    /** 按实际供应方判断。同一个驱动可能对应多个任意命名的存储类。 */
    private static String feature(String provisioner) {
        if ("nfs.csi.k8s.io".equals(provisioner)) {
            return "volume-snapshot";
        }
        if ("driver.longhorn.io".equals(provisioner)) {
            return "longhorn-storage";
        }
        return null;
    }

    private Map<String, ComponentFlagDTO> flagsFor(String clusterId, List<String> drivers) {
        if (drivers.stream().noneMatch(d -> feature(d) != null)) {
            return Map.of();
        }
        try {
            return components.flags(clusterId);
        } catch (RuntimeException unavailable) {
            // 组件探测失败只影响相应驱动，仍可使用其他供应方和查看存储类。
            return Map.of();
        }
    }

    private static String warning(String driver, String probeWarning, Map<String, ComponentFlagDTO> flags) {
        String feature = feature(driver);
        ComponentFlagDTO flag = feature == null ? null : flags.get(feature);
        return ComponentFeatureGuard.mergeWarnings(probeWarning, flag == null ? null : flag.warning());
    }

    private static String reason(String driver, String probeIssue, Map<String, ComponentFlagDTO> flags) {
        String feature = feature(driver);
        if (feature == null) {
            return probeIssue;
        }
        ComponentFlagDTO flag = flags.get(feature);
        if (flag == null || !flag.available()) {
            if (flag != null && StringUtils.hasText(flag.reason())) {
                return flag.reason();
            }
            return "暂时无法获取 " + driver + " 组件状态，请重新探测";
        }
        return probeIssue;
    }

    /** 空名称跟随集群默认类。没有默认类仍允许无存储类的静态绑定。 */
    public void requireAvailable(String clusterId, String storageClassName, String action) {
        // 按当前集群的供应器清单校验指定存储类，未指定时检查已声明的默认类。
        requireClass(provisioners(clusterId), storageClassName, action);
    }

    /** 组件一次可以开多块盘。未指定存储类的盘需实际可用的默认类，已有盘不参与。 */
    public void requireProvisioning(String clusterId, Set<String> names, String action) {
        if (names.isEmpty()) {
            return;
        }
        List<StorageClassProvisionerDTO> rows = provisioners(clusterId);
        for (String name : names) {
            StorageClassProvisionerDTO selected = requireClass(rows, name, action);
            if (selected == null) {
                throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                        "无法" + action + "：集群没有默认存储类，请明确选择可用的存储类");
            }
            if (!StringUtils.hasText(selected.getProvisioner()) || "kubernetes.io/no-provisioner".equals(selected.getProvisioner())) {
                throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                        "无法" + action + "：存储类 " + selected.getName() + " 不支持动态供给，请选择其他存储类");
            }
        }
    }

    static StorageClassProvisionerDTO requireClass(List<StorageClassProvisionerDTO> rows, String name, String action) {
        // 未指定名称时逐个校验默认类，返回最后一个匹配项。没有默认类时由调用方处理 null。
        boolean byName = StringUtils.hasText(name);
        StorageClassProvisionerDTO selected = null;
        for (StorageClassProvisionerDTO sc : rows) {
            if (byName ? name.trim().equals(sc.getName()) : Boolean.TRUE.equals(sc.getIsDefault())) {
                check(sc, action);
                selected = sc;
            }
        }
        if (byName && selected == null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "无法" + action + "：未找到存储类 " + name + "，请刷新后重新选择");
        }
        return selected;
    }

    private static void check(StorageClassProvisionerDTO sc, String action) {
        if (StringUtils.hasText(sc.getUnavailableReason())) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "无法" + action + "：存储类 " + sc.getName() + " 不可用，" + sc.getUnavailableReason());
        }
    }

    /**
     * 查询 StorageClass。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     */
    public StorageClassDTO get(String name, String tenantId, String clusterId) {
        return k8s.get(dto(name, tenantId, clusterId));
    }

    /**
     * 查询 StorageClass YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     */
    public String yaml(String name, String tenantId, String clusterId) {
        return k8s.yaml(dto(name, tenantId, clusterId));
    }

    /**设为 / 取消集群默认存储类（管理员）。透传 k8s-server；"设时清掉其它已默认的 SC（单默认）"逻辑在 k8s-core。 */
    public StorageClassDTO setDefault(String name, boolean isDefault, String tenantId, String clusterId) {
        if (isDefault) {
            requireAvailable(clusterId, name, "设置默认存储类");
        }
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
