package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.util.List;

/**
 * PersistentVolumeClaim DTO（基础表单字段）。
 * 规格里只有**容量**能改，且只能往大改（K8s 的规则），还要存储类开了 allowVolumeExpansion ——
 * 两条校验在 platform-api 的 PvcService.update（S4.1）。存储类 / 访问模式仍然创建后不可变。
 */
@Schema(description = "持久卷声明的配置与绑定状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class PersistentVolumeClaimDTO extends BaseResources {
    /** Immutable Kubernetes identity returned by the API server. */
    @Schema(description = "资源唯一标识（Immutable Kubernetes identity returned by the API server.）")
    private String uid;
    /** 仅用于读取实际绑定，不用于创建 PVC。 */
    @Schema(description = "仅用于读取实际绑定，不用于创建 PVC")
    private String volumeName;

    @Schema(description = "存储类名称")
    private String storageClassName;

    /** ReadWriteOnce / ReadWriteMany / ReadOnlyMany / ReadWriteMany */
    @Schema(description = "访问模式（ReadWriteOnce / ReadWriteMany / ReadOnlyMany / ReadWriteMany）")
    private List<String> accessModes;

    /** 请求容量（基础单位：字节） */
    @Schema(description = "请求容量（基础单位：字节）")
    private BigDecimal storage;

    /** 数据来源（可选）：从已有对象填充新卷，如 VolumeSnapshot / PersistentVolumeClaim。对应 spec.dataSourceRef */
    @Schema(description = "数据来源（可选）：从已有对象填充新卷，如 VolumeSnapshot / PersistentVolumeClaim")
    private DataSourceRef dataSourceRef;

    /** 状态：Pending / Bound / Lost（仅查询返回） */
    @Schema(description = "状态：Pending / Bound / Lost（仅查询返回）")
    private String phase;

    /**
     * 这块卷**真能不能在线扩容**（仅查询返回）：{@code unsupported} / {@code csi} / {@code unbacked}
     * （取值见 {@link VolumeExpansion}），读不到对应存储类时是 {@code null}。
     *
     * <p>它由后端算好带下来（判据的唯一算法在 {@code CoreV1StorageClassOperations.fillExpansion}）——
     * 前端**不要**自己拿 {@link #storageClassName} 去猜：判据要 {@code CSIDriver} 名单，前端拿不到；
     * 而只看存储类上的 {@code allowVolumeExpansion} 是假绿灯（2026-10-16 就是这么撞上的）。
     */
    @Schema(description = "持久卷声明的扩容信息")
    private String expansion;

    /**
     * {@code status.conditions} 里 **status=True 的那些 type**（仅查询返回，如 {@code Resizing}、
     * {@code FileSystemResizePending}）。
     *
     * <p>⚠️ 扩容的中间态**不体现在 {@code phase} 上** —— 扩容期间 {@code phase} 一直是
     * {@code Bound}，只有条件里才看得见。不透出来的话，UI 上「正在扩容」看起来和「已经好了」
     * 一模一样，运维会把正常过程当成故障处置（S4.1.3）。
     */
    @Schema(description = "持久卷声明的状态条件")
    private List<String> conditions;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** 仅查询返回。PVC 删除期间 phase 仍可能为 Bound。 */
    @Schema(description = "资源删除时间戳，仅查询时返回")
    private String deletionTimestamp;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/pvcs";
    }

    /** spec.dataSourceRef：TypedObjectReference（apiGroup/kind/name 定位来源对象，namespace 可选）。 */
    @Schema(description = "持久卷声明引用的数据源")
    @Data
    public static class DataSourceRef {
        @Schema(description = "数据源 API 组")
        private String apiGroup;
        @Schema(description = "数据源类型")
        private String kind;
        @Schema(description = "数据源名称")
        private String name;
        @Schema(description = "命名空间名称")
        private String namespace;
    }

}
