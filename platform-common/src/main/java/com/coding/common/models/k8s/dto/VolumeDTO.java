package com.coding.common.models.k8s.dto;

import com.coding.common.models.k8s.ProjectedVolumeDeserializer;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import tools.jackson.databind.annotation.JsonDeserialize;

/** 卷定义。 */
@Data
@Schema(description = "卷定义")
public class VolumeDTO {

    @Schema(description = "卷名称")
    private String name;

    @Schema(description = "卷类型（emptyDir/configMap/secret/persistentVolumeClaim/hostPath/projected/downwardAPI/csi/nfs）")
    private String type;

    @Schema(description = "emptyDir 卷配置")
    private EmptyDirVolumeDTO emptyDir;

    @Schema(description = "configMap 卷配置")
    private ConfigMapVolumeDTO configMap;

    @Schema(description = "secret 卷配置")
    private SecretVolumeDTO secret;

    @Schema(description = "persistentVolumeClaim 卷配置")
    private PvcVolumeDTO persistentVolumeClaim;

    @Schema(description = "hostPath 卷配置")
    private HostPathVolumeDTO hostPath;

    @Schema(description = "projected 卷配置")
    @JsonDeserialize(using = ProjectedVolumeDeserializer.class)
    private ProjectedVolumeDTO projected;

    @Schema(description = "downwardAPI 卷配置")
    private DownwardAPIVolumeDTO downwardAPI;

    @Schema(description = "csi 卷配置")
    private CsiVolumeDTO csi;

    @Schema(description = "nfs 卷配置")
    private NfsVolumeDTO nfs;

}
