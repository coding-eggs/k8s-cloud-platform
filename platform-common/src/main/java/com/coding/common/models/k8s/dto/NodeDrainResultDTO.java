package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** Drain 结果：驱逐 / 跳过（DaemonSet/静态/mirror）/ 失败，均为 ns/name。 */
@Schema(description = "节点驱逐结果，包括已驱逐、跳过和失败的信息")
@Data
public class NodeDrainResultDTO {
    @Schema(description = "已驱逐的 Pod")
    private List<String> evicted = new ArrayList<>();
    @Schema(description = "跳过驱逐的 Pod")
    private List<String> skipped = new ArrayList<>();
    @Schema(description = "驱逐错误")
    private List<String> errors = new ArrayList<>();
}
