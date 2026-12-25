package com.coding.common.models.k8s.dto;

import com.coding.common.models.k8s.BaseResources;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.Date;
import java.util.List;

/**
 * 平台自己的**流水线定义**（表 {@code platform_pipeline}）。
 *
 * <p>⚠️ <b>它不是一个 K8s 对象</b> —— 集群里不留 {@code Pipeline}（spec §3.2）：
 * 每次运行才把 {@link #canvasJson} 渲染成 {@code PipelineSpec} 内联进 {@code PipelineRun}。
 * 所以 {@link #getApiPath()} 返回 null（本类没有 k8s-server 端点），它只是 CRUD 的载体。
 *
 * <p>继承 {@link BaseResources} 是为了白拿 clusterId / namespace / name 三个身份字段 ——
 * 流水线是**命名空间级**资源，与 Deployment/Service 同一个归属。
 */
@Schema(description = "平台流水线定义与构建概览")
@Data
@EqualsAndHashCode(callSuper = true)
public class PipelineDTO extends BaseResources {

    @Schema(description = "ULIDGenerator 生成；create 时忽略")
    private String id;

    @Schema(description = "描述信息")
    private String description;

    /** 画布：节点 + 连线。**流水线的唯一真相源**（含环检测在内的校验在保存时就做） */
    @Schema(description = "画布 JSON：{nodes:[{id,type,config}], edges:[{from,to}]}")
    private String canvasJson;

    /** 集群名（列表跨集群展示用；集群已删除时为 null，前端退回 clusterId） */
    @Schema(description = "只读")
    private String clusterName;

    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    @Schema(description = "仅用于列表。true 时只返回有活动的流水线 ID、各阶段数量、唯一运行名和最近构建分支")
    private Boolean activityOnly;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "列表只读，正在构建的运行数量")
    private Long runningCount;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "列表只读，构建成功后等待自动部署的运行数量")
    private Long waitingDeployCount;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "列表只读，正在自动部署的运行数量")
    private Long deployingCount;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    @Schema(description = "列表只读，仅有一次活跃运行时返回该运行名")
    private String activeRunName;

    /**
     * 不在列表返回仓库 URL、提交正文、历史画布等详情。
     *
     * @param nodeId 节点标识
     * @param revision 构建使用的源码版本
     * @param kind 版本引用类型
     */
    @Schema(description = "流水线构建所用源码节点与版本引用摘要")
    public record BuildRef(
            @Schema(description = "节点标识") String nodeId,
            @Schema(description = "构建使用的源码版本") String revision,
            @Schema(description = "版本引用类型") String kind) {}

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonProperty(access = JsonProperty.Access.READ_ONLY)
    @Schema(description = "上次构建实际参与的 Git 节点及其分支或标签，空 revision 表示默认分支")
    private List<BuildRef> lastBuildRefs;

    @Schema(description = "只读")
    private String createdBy;

    @Schema(description = "只读")
    private Date createdAt;

    @Schema(description = "只读")
    private Date updatedAt;

    /** 该类型不提供独立的 API 路径，返回 null。 */
    @Override
    public String getApiPath() {
        return null;               // 不是 K8s 资源：没有 k8s-server 端点
    }
}
