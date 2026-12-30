package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;
import java.util.Map;

/**
 * 按配方的组件编码注册安装处理器。单例只持有依赖和配置，所有表单结果均归本次操作所有。
 * 公共流程控制权限、操作记录和批次下发，组件只实现自身需要的步骤。
 */
public interface ComponentInstallHandler {

    /**
     * 根据当前表单和历史快照准备组件配置，此时尚未检查升级归属。
     *
     * @param form 本次操作的表单、配方与回填依据
     * @return 仅本次安装使用的处理步骤，不保存原始请求或授权令牌
     * @throws CloudPlatformException 表单不满足组件安装条件
     */
    Prepared prepareInputs(InstallForm form);

    /**
     * 提供当前画像的固定卸载范围。此步骤不能准备安装表单或修改集群。
     *
     * @param recipe 当前集群画像的配方
     * @return 专用卸载计划，未实现卸载保护时返回 null
     */
    default UninstallPlan uninstallPlan(ComponentRecipe recipe) {
        return null;
    }

    /**
     * 预检、确认及排队后复查平台保存的依赖。仅集群内有使用者的组件由执行面检查。
     *
     * @param clusterId 当前平台管理员选择的集群，检查需覆盖其全部租户和命名空间
     * @throws CloudPlatformException 仍有使用者或平台记录无法核实
     */
    default void requireUnused(String clusterId) {
    }

    /** 单次安装的参数处理及执行步骤。默认实现保留通用 Chart 行为。 */
    interface Prepared {

        /** 仅使用通用流程时没有请求级状态。 */
        Prepared NONE = new Prepared() {};

        /**
         * 操作和升级归属检查通过后，对可编辑项及本次恢复的快照进行校验与筛选。
         *
         * @param form 本次操作及生效记录
         * @param values 本次输入和历史发布参数
         * @return 可参与通用合并的参数
         * @throws CloudPlatformException 版本、策略或存储选择无效
         */
        default InstallValues beforeMerge(InstallForm form, InstallValues values) {
            return values;
        }

        /**
         * 校验合并后的配置，按组件表单补充或替换 Chart 参数。
         *
         * @param form 当前操作和历史基线
         * @param values 合并前的表单及历史参数
         * @param merged 已按配方覆盖固定值的发布列表
         * @return 保留配方顺序的发布配置
         * @throws CloudPlatformException 参数不兼容或集群资源不满足要求
         */
        default List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
            return merged;
        }

        /**
         * 是否已按组件的实际 PVC 名称完成存储类检查。
         *
         * @return 为 true 时不再按通用可编辑路径重复检查
         */
        default boolean storageChecked() {
            return false;
        }

        /**
         * 新卷校验通过后才允许解析需要创建桶的表单，凭据在执行阶段签发。
         *
         * @param form 本次提交的表单与历史依据
         * @return 供渲染、快照和后续执行使用的配置，无额外准备时沿用当前实例
         * @throws CloudPlatformException 存储或采集参数无效
         */
        default Prepared afterStorage(InstallForm form) {
            return this;
        }

        /**
         * 补充组件变量并解析模板，保留每条发布的未知占位符策略。
         *
         * @param releases 已完成存储检查的发布列表
         * @param variables 当前安装独占的渲染变量
         * @return 经占位符解析的发布配置
         */
        default List<ReleaseSpec> resolveValues(List<ReleaseSpec> releases, Map<String, String> variables) {
            return InstallValues.resolve(releases, variables);
        }

        /**
         * 生成实际下发的参数，临时执行策略不能覆盖用于回填的快照。
         *
         * @param releases 已解析的快照配置
         * @return 本次提交给执行面的参数
         */
        default List<ReleaseSpec> executionReleases(List<ReleaseSpec> releases) {
            return releases;
        }

        /**
         * 只写入允许回填的表单字段，凭据仅保存引用。
         *
         * @param platform 操作快照的 {@code __platform} 部分
         */
        default void writeSnapshot(Map<String, Object> platform) {
        }

        /**
         * 补充本次请求特有的执行参数，这些字段不从历史快照恢复。
         *
         * @param spec 已填入 Chart 和发布标识的执行规格
         */
        default void configureSpec(ReleaseInstallSpecDTO spec) {
        }

        /**
         * 首次权限复核通过后准备组件资源，异常时停止整批下发。
         *
         * @param releases 将交给执行面的有序发布列表
         */
        default void beforeInstall(List<ReleaseSpec> releases) {
        }

        /**
         * 整批成功后执行组件联动，必须成功的步骤抛错时仍将本次操作记为失败。
         *
         * @param task 当前操作标识及实际下发的发布列表
         * @return 附加到执行结果的提示，无需提示时返回 null
         */
        default String afterInstall(InstallTask task) {
            return null;
        }

        /**
         * 在执行结果已汇总、尚未入库时追加组件验收信息。
         *
         * @param result 本次成功操作的终态记录
         */
        default void completeResult(PlatformComponentOperation result) {
        }
    }
}
