package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.helm.HelmResult;

import java.io.IOException;
import java.nio.file.Path;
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
     * @param request 当前安装或卸载请求
     * @return 专用发布对象，使用通用参数和就绪检查时返回 null
     */
    default ManagedRelease openRelease(ComponentInstallRequestDTO request) {
        return null;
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

        /**
         * 完成存储占用及卸载确认检查后执行卸载。
         *
         * @param helm 延迟执行的卸载操作
         * @return Helm 卸载结果
         */
        HelmResult uninstall(Supplier<HelmResult> helm);
    }
}
