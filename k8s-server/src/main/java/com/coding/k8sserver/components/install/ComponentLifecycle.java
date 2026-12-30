package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.helm.HelmResult;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * 按组件编码注册的执行面生命周期。单例只保存依赖，批次和单次发布的状态归本次调用所有。
 * 安装器负责集群凭据、逐条授权、渲染、失败中止和临时文件清理。
 */
public interface ComponentLifecycle {

    /** 没有额外集群操作的 Chart 使用公共执行流程。 */
    ComponentLifecycle STANDARD = new ComponentLifecycle() {};

    /**
     * 校验目标集群的实时状态。受保护的 Chart 与发布名称在分发前统一检查。
     *
     * @param request 通过发布身份检查的批次
     * @throws CloudPlatformException 当前集群条件不允许提交
     */
    default void preflight(ComponentInstallRequestDTO request) {
    }

    /**
     * 判断首条发布是否只用于引导 CRD，满足时由安装器继续查成功历史。
     *
     * @param request 包含全部有序发布的批次
     * @param release 当前发布
     * @return 已安装过时可以省略的首次引导
     */
    default boolean isBootstrap(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO release) {
        return false;
    }

    /**
     * 逐条复核权限后，按需创建拥有独立节点管理和验收逻辑的发布对象。
     *
     * @param request 当前安装或升级请求
     * @return 专用发布对象，使用通用参数和就绪检查时返回 null
     */
    default ManagedRelease openRelease(ComponentInstallRequestDTO request) {
        return null;
    }

    /**
     * 声明本组件允许删除的完整 Helm 发布清单，顺序即卸载顺序。
     *
     * @return 未实现卸载保护的组件默认返回空列表
     */
    default List<ComponentUninstallTarget> uninstallTargets() {
        return List.of();
    }

    /**
     * 为一个已经核对过的固定发布创建只属于本次请求的卸载对象。
     *
     * @param request 已核对组件和发布清单的请求
     * @param target 执行面本地定义的目标
     * @return 具备现场检查和补偿能力的卸载对象
     * @throws IllegalStateException 未提供组件专用保护
     */
    default ManagedUninstall openUninstall(ComponentInstallRequestDTO request, ComponentUninstallTarget target) {
        throw new IllegalStateException("缺少组件卸载保护");
    }

    /**
     * 通过 Helm 预检后读取组件现状，准备成功后才能执行的变更。
     *
     * @param request 本次操作
     * @param release 当前 Helm 发布
     * @param chartDir 当前 Chart 的本地目录
     * @return 仅在 Helm 成功后执行的操作，不需要变更时为空操作
     * @throws IOException 无法读取 Chart 配置
     */
    default Runnable beforeInstall(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO release,
                                   Path chartDir) throws IOException {
        return () -> {};
    }

    /**
     * Helm 安装成功后、开始下一个 release 前执行专项配置。
     *
     * @param clusterId 目标集群标识
     * @param release 本次已经安装成功的发布规格
     * @return 追加到当前发布明细的提示，无需补充时返回 null
     * @throws IllegalStateException 联动失败，当前发布记为失败并停止后续安装
     */
    default String afterInstall(String clusterId, ReleaseInstallSpecDTO release) {
        return null;
    }

    /** 需要独立检查节点、管理磁盘和补偿本次写入的发布。实例不能跨请求复用。 */
    interface ManagedRelease {

        /**
         * 生成经过节点和磁盘预检的参数。
         *
         * @return 交给镜像覆盖和 Helm 渲染的参数
         */
        Map<String, Object> values();

        /**
         * 对需要严格预检的组件拦截服务端预检错误。
         *
         * @param dryRun 服务端预检结果
         * @throws IllegalStateException 不允许继续安装
         */
        void checkDryRun(HelmResult dryRun);

        /**
         * 在 Helm 执行前后维护节点标记、核对验收结果并按需补偿。
         *
         * @param helm 延迟执行的安装操作
         * @return Helm 安装结果
         */
        HelmResult install(Supplier<HelmResult> helm);
    }

    /** 每次预检和执行都创建新的对象，预检只能读取资源，不能改变集群状态。 */
    interface ManagedUninstall {
        /**
         * 只读核对发布归属及业务占用，任何不确定的条件都必须阻断。
         *
         * @return 可以用于并发比较的资源版本摘要
         * @throws CloudPlatformException 归属、占用或资源版本未通过检查
         */
        String revision();

        /**
         * 组件卸载钩子的等待时限，仅用于本次发布。
         *
         * @return 组件要求的 Helm 等待时长，零表示沿用普通卸载参数
         */
        default Duration hookTimeout() {
            return Duration.ZERO;
        }

        /**
         * 复核占用和归属后执行卸载，必要时补偿本次写入。
         *
         * @param helm 延迟执行的卸载操作
         * @return Helm 卸载结果
         */
        HelmResult uninstall(Supplier<HelmResult> helm);

        /**
         * 在管理员和连接复核后、启动 Helm 前执行必须由在线控制器完成的清理。
         *
         * @param recheck 多步清理中再次写入前的管理员和连接复核
         * @return 是否已执行清理，执行后公共流程须再次复核管理员和连接
         * @throws CloudPlatformException 无法确认清理已完成，此时保留控制器并停止 Helm
         */
        default boolean prepareRemoval(Runnable recheck) {
            return false;
        }

        /**
         * 读取本次卸载后的清理或补偿提示，卸载抛出异常时也可读取。
         *
         * @return 需人工核查的事项，无需核查时返回 null
         */
        String uninstallWarning();
    }
}
