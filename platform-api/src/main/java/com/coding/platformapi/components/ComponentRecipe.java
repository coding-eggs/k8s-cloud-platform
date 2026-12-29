package com.coding.platformapi.components;

import java.util.List;

/**
 * 某画像下一条组件的安装方式。
 *
 * @param profile          MANAGEMENT / BUSINESS
 * @param releases         该画像要装的 release（通常 1 个）
 * @param requires         前置组件 code（安装前检查必需服务是否可用）
 * @param platformAlerting 安装/升级成功后是否下发平台告警联动对象
 *                         （Secret {@code platform-alert-token} + AlertmanagerConfig {@code platform-webhook}）
 * @param thanosRemoteWrite 是否引用 {@code ${thanos.receive.url}}（表单里要填 Thanos Receive 地址）
 * @param thanosInstall     是否同时安装 Thanos（管理集群，表单里要填 MinIO/凭证 Secret）
 * @param calicoNetwork     安装时是否要填 Pod CIDR 与封装方式（calico）
 * @param thanosReceiveDefault 该画像下 Thanos Receive 地址的**预填默认值**（可空）。
 *                         管理集群用集群内 receive 地址（同集群 Service 名），业务集群为空、
 *                         由平台配置 {@code thanos.receive.url} 预填。表单里始终可改。
 * @param tektonProfile     安装时是否让用户选 Tekton 的 profile（lite / basic / all，默认 all）。
 *                          值通过占位符 {@code ${tekton.profile}} 落进 TektonConfig。
 * @param otel              OTel 采集栈的表单开关；非 OTel 组件为 null。
 * @param seaweedStorage    对象存储（SeaweedFS）的安装参数：StorageClass + 三个组件的容量与副本数。
 *                          这些值落在**嵌套结构**里（{@code volume.dataDirs} 是 list），
 *                          editableValues 的「路径 → 标量」模型表达不了，故按表单参数单独传。
 * @param harborRegistry    Harbor 的安装参数：暴露方式 + 访问地址 + 端口。暴露方式决定
 *                          Service/HTTPRoute 的形态与 {@code externalURL}（见 {@code applyHarborValues}）。
 */
public record ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                              boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                              boolean calicoNetwork, String thanosReceiveDefault, boolean tektonProfile,
                              OtelRecipe otel, boolean seaweedStorage, boolean harborRegistry) {

    /** 保留 11 参形态（不含 harborRegistry）：现有调用点不必改动 */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                           boolean calicoNetwork, String thanosReceiveDefault, boolean tektonProfile,
                           OtelRecipe otel, boolean seaweedStorage) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, thanosInstall,
                calicoNetwork, thanosReceiveDefault, tektonProfile, otel, seaweedStorage, false);
    }

    /** 保留 10 参形态（不含 seaweedStorage / harborRegistry）：现有调用点不必改动 */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                           boolean calicoNetwork, String thanosReceiveDefault, boolean tektonProfile,
                           OtelRecipe otel) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, thanosInstall,
                calicoNetwork, thanosReceiveDefault, tektonProfile, otel, false, false);
    }

    /** 默认既不联动告警、也不上报 Thanos 的简写 */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires) {
        this(profile, releases, requires, false, false, false, false, null, false, null, false, false);
    }

    /**
     * 仅指定平台告警联动，默认不配置 Thanos 远程写入或其他组件专用表单。
     *
     * @param profile 组件适用的集群画像
     * @param releases 按安装顺序排列的发布规格
     * @param requires 安装前必须就绪的组件编码
     * @param platformAlerting 安装或升级成功后是否配置平台告警联动
     */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting) {
        this(profile, releases, requires, platformAlerting, false, false, false, null, false, null,
                false, false);
    }

    /**
     * 分别设置告警联动和远程写入。启用远程写入不会同时安装 Thanos。
     *
     * @param profile 组件适用的集群画像
     * @param releases 按安装顺序排列的发布规格
     * @param requires 安装前必须就绪的组件编码
     * @param platformAlerting 安装或升级成功后是否配置平台告警联动
     * @param thanosRemoteWrite 是否需要填写 Thanos Receive 地址
     */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, false, false, null, false,
                null, false, false);
    }

    /**
     * 分别指定是否向 Thanos 写入数据、是否部署 Thanos。配方不预填接收地址。
     *
     * @param profile 组件适用的集群画像
     * @param releases 按安装顺序排列的发布规格
     * @param requires 安装前必须就绪的组件编码
     * @param platformAlerting 安装或升级成功后是否配置平台告警联动
     * @param thanosRemoteWrite 是否需要填写 Thanos Receive 地址
     * @param thanosInstall 是否在本次安装中部署 Thanos
     */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, thanosInstall, false, null,
                false, null, false, false);
    }

    /**
     * 增加 Calico 网络参数开关。Thanos 接收地址仍由表单或平台配置提供。
     *
     * @param profile 组件适用的集群画像
     * @param releases 按安装顺序排列的发布规格
     * @param requires 安装前必须就绪的组件编码
     * @param platformAlerting 安装或升级成功后是否配置平台告警联动
     * @param thanosRemoteWrite 是否需要填写 Thanos Receive 地址
     * @param thanosInstall 是否在本次安装中部署 Thanos
     * @param calicoNetwork 是否需要配置 Pod 网段和封装方式
     */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                           boolean calicoNetwork) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, thanosInstall, calicoNetwork,
                null, false, null, false, false);
    }

    /**
     * 为当前集群画像指定 Thanos 接收地址的预填值。此重载不启用 Tekton、OTel、SeaweedFS 或 Harbor 表单。
     *
     * @param profile 组件适用的集群画像
     * @param releases 按安装顺序排列的发布规格
     * @param requires 安装前必须就绪的组件编码
     * @param platformAlerting 安装或升级成功后是否配置平台告警联动
     * @param thanosRemoteWrite 是否需要填写 Thanos Receive 地址
     * @param thanosInstall 是否在本次安装中部署 Thanos
     * @param calicoNetwork 是否需要配置 Pod 网段和封装方式
     * @param thanosReceiveDefault 当前画像下预填的接收地址，可为空
     */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                           boolean calicoNetwork, String thanosReceiveDefault) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, thanosInstall, calicoNetwork,
                thanosReceiveDefault, false, null, false, false);
    }

    /** 保留 9 参形态（不含 otel / seaweedStorage / harborRegistry）：现有调用点不必改动 */
    public ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                           boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                           boolean calicoNetwork, String thanosReceiveDefault, boolean tektonProfile) {
        this(profile, releases, requires, platformAlerting, thanosRemoteWrite, thanosInstall, calicoNetwork,
                thanosReceiveDefault, tektonProfile, null, false, false);
    }
}
