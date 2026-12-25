package com.coding.common.models.pipeline;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 「把这张画布渲染一下」的入参。k8s-server 的 {@code POST /pipelineruns/render} 收它。
 *
 * <p>⚠️ 住在 platform-common 是因为**两端都要看得见**：platform-api 发它（触发前的校验与预览），
 * k8s-server 收它。渲染本身在 k8s-server —— platform-api 不碰 fabric8（spec §7 的改定块）。
 *
 * @param canvasJson 待渲染的画布 JSON
 * @param connections **只有创建运行那条路径才带**（预览一律不带，见 {@link PipelineConnectionRef}）
 */
@Schema(description = "流水线画布与渲染所需的连接信息")
public record PipelineCanvasRequest(
        @Schema(description = "画布 JSON：{nodes:[{id,type,config}], edges:[{from,to}]}")
        String canvasJson,
        @Schema(description = "创建运行时使用的连接信息，预览时不传") List<PipelineConnectionRef> connections) {

    /** 预览与保存校验用：**不带任何凭据**。 */
    public PipelineCanvasRequest(String canvasJson) {
        this(canvasJson, List.of());
    }
}
