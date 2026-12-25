package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.math.BigDecimal;
import java.util.List;

/**
 * PersistentVolume DTO（集群级资源，无命名空间）。
 * 平台侧只读：供 PVC 详情查看绑定的 PV；PV 本身由集群/存储供应方管理。
 */
@Schema(description = "持久卷的配置与绑定状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class PersistentVolumeDTO extends BaseResources {

    /** 容量（基础单位：字节，来自 spec.capacity.storage） */
    @Schema(description = "容量（基础单位：字节，来自 spec.capacity.storage）")
    private BigDecimal capacity;

    /** ReadWriteOnce / ReadWriteMany / ReadOnlyMany / ReadWriteOncePod */
    @Schema(description = "访问模式（ReadWriteOnce / ReadWriteMany / ReadOnlyMany / ReadWriteOncePod）")
    private List<String> accessModes;

    /** 存储类名称 */
    @Schema(description = "存储类名称")
    private String storageClassName;

    /** 回收策略：Retain / Delete / Recycle */
    @Schema(description = "回收策略：Retain / Delete / Recycle")
    private String reclaimPolicy;

    /** 状态：Available / Bound / Released / Failed（仅查询返回） */
    @Schema(description = "状态：Available / Bound / Released / Failed（仅查询返回）")
    private String phase;

    /** 绑定的 PVC 命名空间（来自 spec.claimRef，仅查询返回） */
    @Schema(description = "绑定的 PVC 命名空间（来自 spec.claimRef，仅查询返回）")
    private String claimNamespace;

    /** 绑定的 PVC 名称（来自 spec.claimRef，仅查询返回） */
    @Schema(description = "绑定的 PVC 名称（来自 spec.claimRef，仅查询返回）")
    private String claimName;
    @Schema(description = "绑定的持久卷声明 UID")
    private String claimUid;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/persistentvolumes";
    }

}
