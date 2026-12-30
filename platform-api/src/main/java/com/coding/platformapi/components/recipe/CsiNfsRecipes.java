package com.coding.platformapi.components.recipe;

import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.DeepMerge;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.recipe.RecipeDefinition.field;

/** NFS CSI 的驱动、存储类和快照类发布配置。 */
public final class CsiNfsRecipes {
    private CsiNfsRecipes() {
    }

    /** 两个阶段共享存储参数。卷默认保留，快照默认删除，两组选项顺序不同。 */
    public static RecipeDefinition definition() {
        return RecipeDefinition.bothProfiles(profile -> ComponentRecipe.builder(profile, CSI_NFS_RELEASES)
                        .supportedActions(ComponentRecipe.STANDARD_WITH_UNINSTALL)
                        .build(),
                field(CSI_NFS_SERVER_KEY, "NFS 服务地址（必填，安装后不可改）", "存储类 nfs-csi"),
                field(CSI_NFS_SHARE_KEY, "NFS 导出目录（必填，安装后不可改）", "存储类 nfs-csi"),
                field(CSI_NFS_RECLAIM_KEY, "PVC 删除后的数据（安装后不可改）", "存储类 nfs-csi", "Retain", "Delete"),
                field("volumeSnapshotClass.deletionPolicy", "快照删除后的数据", "卷快照", "Delete", "Retain"));
    }

    /** 新建的存储类名：避开集群上已有的 nfs-subdir 存储类（如 nfs-client），两者并存、互不影响 */
    public static final String CSI_NFS_STORAGE_CLASS = "nfs-csi";

    public static final String CSI_NFS_SERVER_KEY = "storageClass.parameters.server";
    public static final String CSI_NFS_SHARE_KEY = "storageClass.parameters.share";
    public static final String CSI_NFS_RECLAIM_KEY = "storageClass.reclaimPolicy";

    /**
     * NFS 地址 / 导出目录必须由表单给（默认空串，{@code ComponentInstallService} 校验必填）。
     * 回收策略默认 Retain：这个存储类要用来承接迁移数据，误删 PVC 不该连带删数据。
     */
    private static Map<String, Object> csiNfsEditable() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put(CSI_NFS_SERVER_KEY, "");
        out.put(CSI_NFS_SHARE_KEY, "");
        out.put(CSI_NFS_RECLAIM_KEY, "Retain");
        out.put("volumeSnapshotClass.deletionPolicy", "Delete");
        return out;
    }

    /**
     * 两遍共用的契约值。{@code volumeSnapshotClass.create} <b>有意不写在这里</b>：
     * 第一遍新装时取 chart 默认 false；重装/编辑时从快照继承 true，
     * 这样升级不会先删掉快照类再建回来（写死 false 就会）。
     *
     * <p>不设默认存储类：是否切默认由管理员迁移完数据后自己决定。
     * 不设 mountOptions：让客户端和 NFS 服务端自己协商协议版本。
     */
    private static Map<String, Object> csiNfsContract() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("externalSnapshotter", Map.of("enabled", true,
                "customResourceDefinitions", Map.of("enabled", true)));
        out.put("controller", Map.of("enableSnapshotter", true));
        out.put("storageClass", Map.of("create", true, "name", CSI_NFS_STORAGE_CLASS,
                "volumeBindingMode", "Immediate"));
        out.put("volumeSnapshotClass", Map.of("name", "nfs-csi-snapclass"));
        return out;
    }

    /**
     * 第一遍：驱动 + 快照控制器 + CRD + 存储类。
     * 第二遍才建 VolumeSnapshotClass：CRD 在 templates 里，同一份 manifest 里带 CR 会报
     * {@code no matches for kind}（与 Tekton、OTel 一样需要分阶段安装）。
     */
    private static final List<ReleaseSpec> CSI_NFS_RELEASES = List.of(
            new ReleaseSpec("platform-csi-driver-nfs", "kube-system", "csi-driver-nfs", "4.13.6",
                    csiNfsContract(), csiNfsEditable()).asPrimary().withAppVersion("4.13.6"),
            // 第二遍仅追加创建开关，保留第一遍声明的快照类名称。
            new ReleaseSpec("platform-csi-driver-nfs", "kube-system", "csi-driver-nfs", "4.13.6",
                    DeepMerge.merge(csiNfsContract(),
                            Map.of("volumeSnapshotClass", Map.of("create", true))),
                    csiNfsEditable()).withAppVersion("4.13.6"));
}
