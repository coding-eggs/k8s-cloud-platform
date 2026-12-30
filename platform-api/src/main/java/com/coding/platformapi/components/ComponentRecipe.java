package com.coding.platformapi.components;

import com.coding.common.models.k8s.dto.ComponentAction;
import lombok.Builder;

import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * 集群画像下的安装配方。声明时按名称开启专项表单，未指定的开关保持关闭。
 *
 * @param profile          集群画像，取 MANAGEMENT 或 BUSINESS
 * @param releases         按执行顺序排列的发布步骤，同名发布可能分为多个阶段
 * @param requires         安装前需确认就绪的前置组件编码
 * @param platformAlerting 安装/升级成功后是否下发平台告警联动对象
 *                         （Secret {@code platform-alert-token} + AlertmanagerConfig {@code platform-webhook}）
 * @param thanosRemoteWrite 是否引用 {@code ${thanos.receive.url}}（表单里要填 Thanos Receive 地址）
 * @param thanosInstall     是否同时安装 Thanos（管理集群，表单里要填 MinIO/凭证 Secret）
 * @param calicoNetwork     安装时是否要填 Pod CIDR 与封装方式（calico）
 * @param thanosReceiveDefault 管理集群预填集群内的 Thanos Receive 地址，业务集群无默认地址。
 *                         本次表单和历史快照中的地址都优先于此值。
 * @param tektonProfile     安装时是否让用户选 Tekton 的 profile（lite / basic / all，默认 all）。
 *                          值通过占位符 {@code ${tekton.profile}} 落进 TektonConfig。
 * @param otel              OTel 采集栈的表单选项，其他组件为 null
 * @param seaweedStorage    是否启用 SeaweedFS 的存储类、容量与副本数表单，单独组装嵌套的卷参数
 * @param harborRegistry    是否启用 Harbor 专用表单，由暴露方式决定 Service、HTTPRoute 和外部地址
 * @param supportedActions  该画像的配方支持的操作，提交时仍需核对权限和组件实际状态
 */
@Builder(builderMethodName = "")
public record ComponentRecipe(String profile, List<ReleaseSpec> releases, List<String> requires,
                              boolean platformAlerting, boolean thanosRemoteWrite, boolean thanosInstall,
                              boolean calicoNetwork, String thanosReceiveDefault, boolean tektonProfile,
                              OtelRecipe otel, boolean seaweedStorage, boolean harborRegistry,
                              Set<ComponentAction> supportedActions) {

    /** 普通配方保留编辑兼容操作，复用和卸载必须在目录中单独声明。 */
    public static final Set<ComponentAction> STANDARD_ACTIONS =
            Set.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.EDIT);

    /** 已实现卸载保护的普通 Chart 仍可编辑，Longhorn 和 GPU 保持各自的动作范围。 */
    public static final Set<ComponentAction> STANDARD_WITH_UNINSTALL =
            Set.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.EDIT, ComponentAction.UNINSTALL);

    /** 目录由所有请求共享，构造时固定发布列表、依赖和有序的操作集合。 */
    public ComponentRecipe {
        releases = List.copyOf(releases);
        requires = List.copyOf(requires);
        // 状态接口按枚举声明顺序返回操作，显式空集表示不允许任何操作。
        supportedActions = supportedActions.isEmpty() ? Set.of()
                : Collections.unmodifiableSet(EnumSet.copyOf(supportedActions));
    }

    /**
     * 从指定画像和发布顺序开始声明配方。默认无前置依赖，使用普通安装、升级和兼容编辑操作。
     *
     * @param profile 目标集群画像
     * @param releases 按执行顺序排列的全部发布步骤，同一发布可以分阶段执行
     * @return 本次声明专用的构造器，专项能力及操作范围由组件显式指定
     */
    public static ComponentRecipeBuilder builder(String profile, List<ReleaseSpec> releases) {
        return new ComponentRecipeBuilder().profile(profile).releases(releases)
                .requires(List.of()).supportedActions(STANDARD_ACTIONS);
    }
}
