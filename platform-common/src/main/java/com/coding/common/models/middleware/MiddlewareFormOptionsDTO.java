package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/**
 * 中间件创建表单的可选项（命名空间 / StorageClass）。
 *
 * <p>为什么由后端算：命名空间要按租户分配表收窄，StorageClass 是集群级、
 * 其读端点只对管理员开放（{@code V2026_10_07_3}）—— 两者都不能让前端自己拼。
 */
@Schema(description = "创建中间件实例时可选的资源与环境检查结果")
@Data
public class MiddlewareFormOptionsDTO {

    /** 当前租户（管理员代建时为全部）可用的命名空间，按名字排序 */
    @Schema(description = "当前租户（管理员代建时为全部）可用的命名空间，按名字排序")
    private List<String> namespaces;

    /** 集群里可选的 StorageClass 名（不含"用集群默认"这一项，前端用空值表达） */
    @Schema(description = "集群里可选的 StorageClass 名（不含\"用集群默认\"这一项，前端用空值表达）")
    private List<String> storageClasses;
    /** 按名称列出不可用的存储类，空键表示使用默认类时的阻断原因。 */
    @Schema(description = "按名称列出不可用的存储类，空键表示使用默认类时的阻断原因")
    private Map<String, String> storageClassIssues;
    @Schema(description = "存储类警告")
    private Map<String, String> storageClassWarnings;

    /** Milvus 平台桶依赖当前集群的对象存储服务。 */
    @Schema(description = "Milvus 平台桶依赖当前集群的对象存储服务")
    private boolean objectStorageAvailable;
    @Schema(description = "对象存储异常信息")
    private String objectStorageIssue;
    @Schema(description = "对象存储警告")
    private String objectStorageWarning;
    @Schema(description = "平台镜像异常信息")
    private String platformImageIssue;
    @Schema(description = "平台镜像警告")
    private String platformImageWarning;
}
