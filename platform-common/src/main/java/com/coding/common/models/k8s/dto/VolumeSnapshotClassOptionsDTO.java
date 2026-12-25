package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/**
 * {@code POST /volumesnapshotclasses/options} 的返回。快照类、快照内容和快照本体可能只有一部分可用。
 */
@Data
@Schema(description = "快照类候选（含 CRD 是否已装）")
public class VolumeSnapshotClassOptionsDTO {

    @Schema(description = "集群是否提供 VolumeSnapshotClass v1 API")
    private boolean crdInstalled;

    @Schema(description = "snapshot.storage.k8s.io/v1 实际提供的卷快照资源复数名，旧版响应未提供时为 null")
    private List<String> servedResources;

    @Schema(description = "可选的卷快照类")
    private List<VolumeSnapshotClassOptionDTO> classes = new ArrayList<>();
}
