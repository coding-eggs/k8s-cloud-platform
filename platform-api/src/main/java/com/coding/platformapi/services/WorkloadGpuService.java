package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.GpuSchedulingPreview;
import com.coding.common.models.k8s.dto.GpuWorkloadOptions;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 为工作负载提供 GPU 规格查询和调度预览。 */
@Service
@RequiredArgsConstructor
public class WorkloadGpuService {
    private final K8sComponentClient client;

    /**
     * 查询工作负载可用的 GPU 规格。
     *
     * @param body 工作负载及其所属的资源范围
     * @return GPU 规格与配额状态
     */
    public GpuWorkloadOptions options(WorkloadDTO body) {
        return client.workloadGpuOptions(body);
    }

    /**
     * 按单个 Pod 预览 GPU 调度结果。
     *
     * @param body 含调度条件的工作负载
     * @return 节点匹配统计和调度提示
     */
    public GpuSchedulingPreview preview(WorkloadDTO body) {
        return client.workloadGpuPreview(body);
    }
}
