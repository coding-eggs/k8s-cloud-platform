package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.Map;

/**
 * 卸载时只允许匹配平台固定的 Helm 发布，不接收用户提供的发布地址。
 *
 * @param namespace 发布所在命名空间
 * @param releaseName Helm 发布名
 * @param chartCode 内置 Chart 编码
 * @param chartVersion 配方声明的 Chart 版本，非集群现场探测版本
 */
@Schema(description = "可卸载的固定 Helm 发布")
public record ComponentUninstallTarget(
        @Schema(description = "发布所在命名空间") String namespace,
        @Schema(description = "固定 Helm 发布名") String releaseName,
        @Schema(description = "平台内置 Chart 编码") String chartCode,
        @Schema(description = "配方声明的 Chart 版本") String chartVersion) {

    /**
     * 只构造固定标识和卸载确认字段，不携带安装参数、仓库或单独下发的清单。
     *
     * @param confirmation 预检时为空映射，执行时含确认名和版本
     * @return 本次调用独立的发布规格
     */
    public ReleaseInstallSpecDTO spec(Map<String, Object> confirmation) {
        ReleaseInstallSpecDTO spec = new ReleaseInstallSpecDTO();
        spec.setNamespace(namespace);
        spec.setReleaseName(releaseName);
        spec.setChartCode(chartCode);
        spec.setChartVersion(chartVersion);
        spec.setValues(confirmation);
        return spec;
    }

    /** 仅确认参数由调用方传入，其余字段必须与固定目标一致，禁止夹带安装参数或清单。 */
    public boolean matches(ReleaseInstallSpecDTO supplied) {
        return supplied != null && spec(supplied.getValues()).equals(supplied);
    }
}
