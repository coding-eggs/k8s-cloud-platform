package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;

/** 一个对象的现读状态：READY / PENDING / MISSING / FAILED。 */
@Schema(description = "应用资源对象的实时状态")
@Data
public class AppObjectStatusDTO {

    @Schema(description = "资源类型")
    private String kind;

    @Schema(description = "资源名称")
    private String name;

    @Schema(description = "资源状态")
    private String state;

    @Schema(description = "状态说明")
    private String message;

    /**
     * 工作负载未就绪时下钻到 Pod 的进展 / 问题（如「Pod x：拉取镜像失败 ImagePullBackOff（…）」），
     * 每条一行，最多几条；就绪或非工作负载为空。
     */
    @Schema(description = "工作负载未就绪时下钻到 Pod 的进展 / 问题（如「Pod x：拉取镜像失败 ImagePullBackOff（…）」）， 每条一行，最多几条；就绪或非工作负载为空")
    private List<String> podIssues;

    /** Service 且为 NodePort 类型时，第一个端口线上实际的 nodePort（自动分配的只有集群知道）；其余为空。 */
    @Schema(description = "Service 且为 NodePort 类型时，第一个端口线上实际的 nodePort（自动分配的只有集群知道）；其余为空")
    private Integer nodePort;
}
