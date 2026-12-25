package com.coding.platformapi.k8s;

import com.coding.common.models.k8s.dto.WorkerExpansion;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import java.util.List;
import java.util.Map;

/** 转发节点扩容请求。创建、复查、取消和列表查询都返回节点状态列表。 */
@Component
@RequiredArgsConstructor
public class K8sWorkerExpansionClient {
    private final K8sServerGateway gateway;

    /** 通过执行面创建工作节点扩容任务。 */
    public List<WorkerExpansion.Status> create(WorkerExpansion.Request request) {
        return post("create", request);
    }

    /** 通过执行面重新核对节点状态。 */
    public List<WorkerExpansion.Status> recheck(WorkerExpansion.Target request) {
        return post("recheck", request);
    }

    /** 通过执行面取消扩容任务。 */
    public List<WorkerExpansion.Status> cancel(WorkerExpansion.Target request) {
        return post("cancel", request);
    }

    private List<WorkerExpansion.Status> post(String operation, Object body) {
        return gateway.exchange(HttpMethod.POST, "/nodes/expansion/" + operation, null, body,
                gateway.listResponseType(WorkerExpansion.Status.class));
    }

    /**
     * 通过执行面查询扩容记录。
     *
     * @param clusterId 目标集群标识
     */
    public List<WorkerExpansion.Status> list(String clusterId) {
        return gateway.exchange(HttpMethod.GET, "/nodes/expansion/list", Map.of("clusterId", clusterId), null,
                gateway.listResponseType(WorkerExpansion.Status.class));
    }
}
