package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.List;
import java.util.Map;

/** 平台根据配方确定的单个发布。卸载仅使用固定目标和确认参数。 */
@Schema(description = "单个 Helm 发布的操作规格")
@Data
public class ReleaseInstallSpecDTO {
    @Schema(description = "Helm 发布名称")
    private String releaseName;
    @Schema(description = "命名空间名称")
    private String namespace;
    /** 内置 chart 的目录名，如 metrics-server */
    @Schema(description = "内置 chart 的目录名，如 metrics-server")
    private String chartCode;
    /** 目标 chart 版本，如 1.0.0 */
    @Schema(description = "目标 chart 版本，如 1.0.0")
    private String chartVersion;
    /** 安装时合并平台契约和可编辑值，卸载时仅携带确认参数 */
    @Schema(description = "安装时为合并后的 values。卸载只传 confirmRelease 和 uninstallRevision，预检时为空映射")
    private Map<String, Object> values;
    /**
     * 安装方式：null = 普通 Helm release；{@code SERVER_SIDE_APPLY} = 渲染后直接 server-side apply，
     * 不建 Helm release。只给超大 chart 用 —— Helm 把整个 chart 存进 release Secret，
     * 超过 1MiB 就装不了（Calico 的 CRD chart 渲染后 3.5MB，2026-10-22 实测）。
     */
    @Schema(description = "安装方式：null = 普通 Helm release；SERVER_SIDE_APPLY = 渲染后直接 server-side apply， 不建 Helm release")
    private String applyMode;

    /**
     * 镜像仓库（host[:端口]，不带 scheme）与项目：非空时 k8s-server 会把 **chart 自带 values.yaml** 里的
     * 镜像改写到这个仓库，再与 {@link #values} 合并。
     *
     * <p>为什么改写发生在 k8s-server：镜像绝大多数来自 chart 的默认 values（不在平台 values 里），
     * 而 chart 文件只随 k8s-server 分发 —— platform-api 看不到它们。
     */
    @Schema(description = "镜像仓库（host[:端口]，不带 scheme）与项目：非空时 k8s-server 会把 chart 自带 values.yaml 里的 镜像改写到这个仓库，再与 values 合并")
    private String imageRegistryHost;
    @Schema(description = "镜像仓库项目")
    private String imageRegistryProject;

    /** 仅供发布前与现有 Gateway 合并校验，不写入 Helm values。旧调用方未提供时跳过。 */
    @Schema(description = "Istio 或 Harbor 本次计划启用的网关监听，供执行面在发布前核对冲突")
    private List<GatewayListenerDTO> gatewayListeners;

    /** 仅用于 tigera-operator 的安装后配置，不属于 Helm values。升级未明确修改时为空。 */
    @Schema(description = "仅用于 tigera-operator 的安装后配置，不属于 Helm values")
    private Boolean calicoHostEndpointAutoCreate;
    /** 修改已安装集群的开关时，携带表单读取的 KubeControllersConfiguration 版本。 */
    @Schema(description = "修改已安装集群的开关时，携带表单读取的 KubeControllersConfiguration 版本")
    private String calicoHostEndpointResourceVersion;

    /** {@link #applyMode} 的取值：渲染结果直接落盘，不建 Helm release */
    public static final String APPLY_SERVER_SIDE = "SERVER_SIDE_APPLY";
}
