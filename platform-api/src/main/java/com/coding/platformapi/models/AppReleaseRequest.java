package com.coding.platformapi.models;

import lombok.Data;

import java.util.List;
import java.util.Map;

/** 发布相关接口的入参。 */
@Data
public class AppReleaseRequest {

    private String appId;

    private String tenantId;

    /** 勾选发布的服务 key（含待删除的） */
    private List<String> serviceKeys;

    /** 服务 key → 本次要用的镜像 tag（可空） */
    private Map<String, String> images;
    private BuildArtifact artifact;

    /**
     * 把流水线运行和构建节点关联到待发布服务。
     *
     * @param runName 流水线运行名称
     * @param nodeName 构建节点名称
     * @param serviceKey 产物对应的服务键
     */
    public record BuildArtifact(String runName, String nodeName, String serviceKey) {}

    /** 普通发布只接受用户的补充说明，提交信息由后端从构建归档生成。 */
    private String note;

    private Integer releaseNo;

    private Long executionId;
}
