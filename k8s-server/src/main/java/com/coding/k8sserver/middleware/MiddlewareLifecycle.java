package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.List;

/** 实例的五种执行操作。公共入口已选定当前访问身份，具体实现只处理本次请求。 */
interface MiddlewareLifecycle {

    /**
     * 提交新实例及其配套资源，核心资源失败时执行原有补偿。
     *
     * @param client 当前命名空间的客户端
     * @param request 已完成配额与监控检查的创建请求
     * @throws RuntimeException 核心资源创建失败
     */
    void create(KubernetesClient client, MiddlewareCreateRequestDTO request);

    /**
     * 调整实例规格或补开业务指标。
     *
     * @param client 当前命名空间的客户端
     * @param request 规格和可选能力的变更
     * @throws RuntimeException 操作不受支持或资源更新失败
     */
    void scale(KubernetesClient client, MiddlewareScaleRequestDTO request);

    /**
     * 按原有保留策略清理实例资源。
     *
     * @param client 当前命名空间的客户端
     * @param request 含数据卷保留选项的删除请求
     * @throws RuntimeException 卸载或数据卷清理失败且原流程要求中止
     */
    void delete(KubernetesClient client, MiddlewareDeleteRequestDTO request);

    /**
     * 读取实例主体与关联资源。可降级的读取失败按块记入告警。
     *
     * @param client 当前命名空间的客户端
     * @param request 实例身份和位置
     * @return 实例实时详情
     * @throws RuntimeException 读取主资源失败
     */
    MiddlewareInstanceLiveDTO detail(KubernetesClient client, MiddlewareDetailRequestDTO request);

    /**
     * 按请求中的实例名顺序读取工作负载和就绪状态。
     *
     * @param client 当前命名空间的客户端
     * @param request 同一产品和命名空间的一组实例
     * @return 每个实例的实时状态
     * @throws RuntimeException 查询集群状态失败
     */
    List<MiddlewareStatusResultDTO> status(KubernetesClient client, MiddlewareStatusRequestDTO request);
}
