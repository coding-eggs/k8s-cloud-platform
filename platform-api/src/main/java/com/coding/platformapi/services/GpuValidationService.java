package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.platformapi.k8s.K8sComponentClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 查询 GPU 验收结果与日志，发起重新验收。 */
@Service
@RequiredArgsConstructor
public class GpuValidationService {
    private final K8sComponentClient client;

    /**
     * 查询 GPU 验收结果。
     *
     * @param query 集群及设备分组条件
     * @return 匹配的验收记录
     */
    public List<GpuValidationView> list(Query query) {
        return client.gpuValidations(query);
    }

    /**
     * 重新验收指定设备分组。
     *
     * @param query 集群及设备分组条件
     * @return 执行面返回的验收状态
     */
    public GpuValidationView retest(Query query) {
        return client.retestGpu(query);
    }

    /**
     * 读取 GPU 验收任务日志。
     *
     * @param query 集群及验收记录标识
     * @return 执行面返回的日志文本
     */
    public String log(Query query) {
        return client.gpuValidationLog(query);
    }
}
