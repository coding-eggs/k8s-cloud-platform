package com.coding.platformapi.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import com.coding.platformapi.models.MiddlewareScaleRequest;

import java.util.Map;

/** 单个中间件产品的平台规则，Spring Bean 名为商店产品编码。租户归属、操作台账和集群调用由公共服务负责。 */
public interface MiddlewareProductHandler {

    /**
     * 在 Operator 和存储检查之前校验产品的部署位置。
     *
     * @param request 已核对租户和命名空间的请求
     * @throws CloudPlatformException 产品在该命名空间不能再创建实例
     */
    default void validatePlacement(MiddlewareCreateRequest request) {
        // 默认允许同一命名空间部署多个实例。
    }

    /**
     * 判断创建时是否必须检查存储类可用性。默认产品在未指定容量时仍需持久卷。
     *
     * @param request 已通过模式和版本校验的请求
     * @return 是否需要检查存储类
     */
    default boolean requiresStorage(MiddlewareCreateRequest request) {
        return true;
    }

    /**
     * 公共资源检查通过后、创建任何配套资源前校验产品规格。
     *
     * @param request 原始表单及已选定的版本
     * @throws CloudPlatformException 产品规格无效
     */
    default void validateCreate(MiddlewareCreateRequest request) {
        // 默认产品只需公共模式和版本校验。
    }

    /**
     * 准备本次创建独占的配套资源。
     *
     * @param request 已校验的创建表单
     * @param operator 创建人
     * @param tenantId 归属租户
     * @param name 平台为本次创建生成的实例名
     * @return 本次创建的配置及补偿操作
     * @throws CloudPlatformException 配套资源无法准备
     */
    default Prepared prepareCreate(MiddlewareCreateRequest request, String operator, String tenantId, String name) {
        return Prepared.NONE;
    }

    /** 无状态产品复用空实现。有外部资源的产品每次创建独立保存凭据和补偿信息。 */
    interface Prepared {
        Prepared NONE = new Prepared() { };

        /**
         * 将非敏感的产品配置写入实例台账。
         *
         * @param request 当前创建请求
         * @param spec 尚未序列化的配置快照
         */
        default void writeSpec(MiddlewareCreateRequest request, Map<String, Object> spec) {
            // 公共字段已由创建入口写入。
        }

        /**
         * 向执行面提供产品专属配置和仅本次使用的凭据。
         *
         * @param dto 已填充公共字段的下发请求
         */
        default void configureCreate(MiddlewareCreateRequestDTO dto) {
            // 默认无须追加字段。
        }

        /**
         * 创建失败后，按是否已经尝试调用集群决定能否回收配套资源。
         *
         * @param k8sCalled 是否已进入集群调用，不能据此判断集群是否成功
         */
        default void onFailure(boolean k8sCalled) {
            // 默认没有平台侧配套资源。
        }
    }

    /**
     * 新开启业务指标前核对与本次规格变更的兼容性。
     *
     * @param request 原始规格调整请求
     * @throws CloudPlatformException 开启采集和指定的规格变更不能同时执行
     */
    default void validateMetricsChange(MiddlewareScaleRequest request) {
        // 默认沿用执行面的规格校验。
    }

    /**
     * 新开启业务指标时补充执行面需要的原始规格。
     *
     * @param dto 本次规格调整请求
     * @param spec 实例台账中的创建配置
     */
    default void configureScale(MiddlewareScaleRequestDTO dto, Map<String, Object> spec) {
        // Operator 产品从集群读取现有规格。
    }

    /**
     * 按同一实例配置生成展示信息和应用注入使用的默认连接。
     *
     * @param instance 已校验归属的实例
     * @return 地址、凭据引用及结构化连接信息
     */
    MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance);

    /**
     * 计算平台允许对外暴露的端点，不分配端口或写入资源。
     *
     * @param instance 已校验归属的实例
     * @param spec 从实例台账解析的配置
     * @return 可选端点或不支持的原因
     */
    MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec);

    /**
     * 仅在组装暴露列表时检查是否提示未开启鉴权，更新前的端点校验不读取此项。
     *
     * @param instance 已校验归属的实例
     * @return 是否需要在页面提示鉴权风险
     */
    default boolean unauthenticated(PlatformMiddlewareInstance instance) {
        return false;
    }
}
