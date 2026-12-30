package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentReleases;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 安装 NFS CSI 驱动前，根据实时 StorageClass 检查连接和回收策略。 */
@Component("csi-driver-nfs")
@RequiredArgsConstructor
public final class CsiNfsInstallHandler implements ComponentInstallHandler, ComponentInstallHandler.Prepared {

    private final K8sClient k8s;
    private final PlatformComponentOperationMapper operations;

    @Override
    public UninstallPlan uninstallPlan(ComponentRecipe recipe) {
        return new UninstallPlan(List.of(ComponentReleases.NFS_CSI),
                "移除 NFS CSI、nfs-csi 存储类、nfs-csi-snapclass 和共享快照控制器，期间请暂停创建卷和快照。",
                "保留快照 CRD、原生 NFS 挂载及服务端目录。不会删除业务卷、快照或命名空间。");
    }

    @Override
    public void requireUnused(String clusterId) {
        // 没有 PVC 的服务草稿及尚未落地的中间件仍可能指定 NFS CSI。
        ComponentUsage.check(operations.selectComponentConsumers(clusterId, false), CsiNfsInstallHandler::usesDriver);
    }

    private static boolean usesDriver(String source, Map<String, Object> config) {
        boolean storage = ComponentReleases.NFS_STORAGE_CLASS.equals(config.get("storageClass"));
        if ("MIDDLEWARE".equals(source)) {
            return storage;
        }
        if (storage && config.get("port") != null && Boolean.TRUE.equals(config.get("persistenceEnabled"))) {
            return true;
        }
        // 应用也能在卷定义中直接引用 CSI 驱动，不经过 StorageClass。
        if (config.get("volumes") instanceof List<?> volumes) {
            return volumes.stream().anyMatch(volume -> volume instanceof Map<?, ?> value
                    && value.get("csi") instanceof Map<?, ?> csi && ComponentReleases.NFS_DRIVER.equals(csi.get("driver")));
        }
        return false;
    }

    @Override
    public Prepared prepareInputs(InstallForm form) {
        return this;
    }

    @Override
    public List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
        // 存储类是集群资源，不能用上次成功快照代替实时配置。
        validateCsiNfsStorageClass(form.request().getClusterId(), merged);
        return merged;
    }

    /**
     * {@code nfs-csi} 存储类的两条规则，都要赶在 helm 之前说人话：
     * <ul>
     *   <li>NFS 地址 / 导出目录必填：空值下 chart 能渲染成功，但建出来的存储类永远开不出卷；</li>
     *   <li>和<b>集群里实际的</b>存储类冲突就拒：StorageClass 的 parameters / reclaimPolicy 不可变，
     *       改了 helm 会在中途被 API server 拒。</li>
     * </ul>
     *
     * <p>比的是线上存储类，<b>不是</b>上次成功操作的快照：
     * <ul>
     *   <li>存储类不在（管理员为了换回收策略先删掉了它）→ 放行，helm 按新值重建 —— 这是改这几项唯一走得通的路；</li>
     *   <li>线上与本次一致 → 放行（快照落后于集群时也能借此对齐：2026-11-07 手工按 Delete 重建过 nfs-csi，
     *       快照还记着 Retain，按快照比会把「对齐到集群」也拦掉）；</li>
     *   <li>不一致 → 拒，并告诉用户要先删存储类。</li>
     * </ul>
     */
    private void validateCsiNfsStorageClass(String clusterId, List<ReleaseSpec> releases) {
        for (ReleaseSpec release : releases) {
            if (!"csi-driver-nfs".equals(release.chartCode())
                    || !(release.contractValues().get("storageClass") instanceof Map<?, ?>)) {
                continue;
            }
            List<StorageClassDTO> live;
            try {
                StorageClassDTO query = new StorageClassDTO();
                query.setClusterId(clusterId);
                // 读取集群中的实际存储类，查询抛错时停止安装，避免误判为首次创建。
                live = k8s.list(query);
            } catch (Exception ex) {
                throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                        "读不到集群里的存储类，无法确认 " + ComponentRecipeCatalog.CSI_NFS_STORAGE_CLASS
                                + " 能否按本次的值更新", ex);
            }
            // 核对 NFS 连接参数及回收策略，已有存储类的不可变字段不能原地修改。
            String problem = csiNfsStorageClassProblem(release, live == null ? List.of() : live);
            if (problem != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, problem);
            }
        }
    }

    /** NFS 连接参数缺失或与同名存储类不兼容时返回原因，允许下发时返回 null。 */
    @SuppressWarnings("unchecked")
    public static String csiNfsStorageClassProblem(ReleaseSpec release, List<StorageClassDTO> liveClasses) {
        Map<String, Object> sc = (Map<String, Object>) release.contractValues().get("storageClass");
        Map<String, Object> params = sc.get("parameters") instanceof Map<?, ?> p
                ? (Map<String, Object>) p : Map.of();
        if (!StringUtils.hasText(String.valueOf(params.getOrDefault("server", "")))
                || !StringUtils.hasText(String.valueOf(params.getOrDefault("share", "")))) {
            return "请填写 NFS 服务地址和导出目录";
        }
        // 固定名称的存储类不存在时允许创建，其他存储类不约束本次参数。
        StorageClassDTO live = liveClasses.stream()
                .filter(c -> ComponentRecipeCatalog.CSI_NFS_STORAGE_CLASS.equals(c.getName()))
                .findFirst().orElse(null);
        if (live == null) {
            return null;
        }
        Map<String, String> wanted = new LinkedHashMap<>();
        // 按 Kubernetes 返回的字符串格式比较参数，保留空值。
        params.forEach((k, v) -> wanted.put(k, v == null ? null : String.valueOf(v)));
        // null = k8s-server 还是旧版、没回这个字段（新版对无参数的存储类回空 map）→ 参数当未知、只比回收策略，
        // 否则先发 platform-api 后发 k8s-server 的窗口里，nfs-csi 的任何编辑都会被误拦
        boolean paramsKnown = live.getParameters() != null;
        Map<String, String> actual = paramsKnown ? live.getParameters() : Map.of();
        // chart 不写 reclaimPolicy 时 k8s 默认 Delete
        String wantedPolicy = sc.get("reclaimPolicy") == null ? "Delete" : String.valueOf(sc.get("reclaimPolicy"));
        String actualPolicy = live.getReclaimPolicy() == null ? "Delete" : live.getReclaimPolicy();
        if ((!paramsKnown || wanted.equals(actual)) && wantedPolicy.equals(actualPolicy)) {
            return null;
        }
        return "存储类 " + ComponentRecipeCatalog.CSI_NFS_STORAGE_CLASS + " 的 NFS 地址、导出目录和回收策略创建后不可修改"
                + "（集群里现在是：" + actual.getOrDefault("server", "?") + ":" + actual.getOrDefault("share", "?")
                + "，回收策略 " + actualPolicy + "）。如需更改，请先删除该存储类（不影响已有的卷），再保存";
    }
}
