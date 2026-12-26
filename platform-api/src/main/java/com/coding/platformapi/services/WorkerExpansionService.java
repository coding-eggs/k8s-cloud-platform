package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.platformapi.k8s.K8sWorkerExpansionClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 管理工作节点扩容任务，节点注册及状态检查由执行面完成。 */
@Service
@RequiredArgsConstructor
public class WorkerExpansionService {
    private final K8sWorkerExpansionClient client;

    /**
     * 创建工作节点扩容任务。
     *
     * @param request 目标集群和待加入的节点
     * @return 各节点的扩容状态
     */
    public List<WorkerExpansion.Status> create(WorkerExpansion.Request request) {
        return client.create(request);
    }

    /**
     * 查询集群的扩容记录。
     *
     * @param clusterId 目标集群标识
     * @return 扩容节点状态列表
     */
    public List<WorkerExpansion.Status> list(String clusterId) {
        return client.list(clusterId);
    }

    /**
     * 重新检查扩容任务的节点注册状态。
     *
     * @param request 目标集群及扩容任务标识
     * @return 复查后的节点状态列表
     */
    public List<WorkerExpansion.Status> recheck(WorkerExpansion.Target request) {
        return client.recheck(request);
    }

    /**
     * 取消尚未完成的节点注册，保留已经完成的注册。
     *
     * @param request 目标集群及扩容任务标识
     * @return 取消后的节点状态列表
     */
    public List<WorkerExpansion.Status> cancel(WorkerExpansion.Target request) {
        return client.cancel(request);
    }
}
