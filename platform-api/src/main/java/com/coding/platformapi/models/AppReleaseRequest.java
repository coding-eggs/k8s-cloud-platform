package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/** 发布相关接口的入参。 */
@Schema(description = "应用发布操作参数")
@Data
public class AppReleaseRequest {

    @Schema(description = "应用标识")
    private String appId;

    @Schema(description = "租户标识")
    private String tenantId;

    /** 勾选发布的服务 key（含待删除的） */
    @Schema(description = "勾选发布的服务 key（含待删除的）")
    private List<String> serviceKeys;

    /** 服务 key → 本次要用的镜像 tag（可空） */
    @Schema(description = "服务 key → 本次要用的镜像 tag（可空）")
    private Map<String, String> images;
    @Schema(description = "发布使用的构建产物")
    private BuildArtifact artifact;

    /**
     * 把流水线运行和构建节点关联到待发布服务。
     *
     * @param runName 流水线运行名称
     * @param nodeName 构建节点名称
     * @param serviceKey 产物对应的服务键
     */
    @Schema(description = "应用服务与流水线运行及构建节点的关联")
    public record BuildArtifact(
            @Schema(description = "流水线运行名称") String runName,
            @Schema(description = "构建节点名称") String nodeName,
            @Schema(description = "产物对应的服务键") String serviceKey) {}

    /** 普通发布只接受用户的补充说明，提交信息由后端从构建归档生成。 */
    @Schema(description = "普通发布只接受用户的补充说明，提交信息由后端从构建归档生成")
    private String note;

    @Schema(description = "发布版本号")
    private Integer releaseNo;

    @Schema(description = "执行记录标识")
    private Long executionId;
}
