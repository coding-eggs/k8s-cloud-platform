package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.GpuValidationWorker;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import java.util.List;
import org.springframework.web.bind.annotation.*;

/** GPU 验收的集群执行接口。 */
@Tag(name = "GPU 验收")
@RestController
@RequestMapping("/components/gpu-validations")
@RequiredArgsConstructor
public class GpuValidationController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final GpuValidationWorker worker;

    /** 声明本控制器采用 PLATFORM 访问边界，供端点授权检查使用。 */
    @Override public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    /**
     * 查询 GPU 验收结果。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 GpuValidationView 列表
     */
    @Operation(summary = "查询 GPU 验收结果")
    @PostMapping
    public ResponseData<List<GpuValidationView>> list(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(worker.list(query.clusterId(), query.groupKey()));
    }

    /**
     * 重新执行 GPU 验收。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 GpuValidationView
     */
    @Operation(summary = "重新执行 GPU 验收")
    @PostMapping("/retest")
    public ResponseData<GpuValidationView> retest(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(worker.retest(query.clusterId(), query.groupKey()));
    }

    /**
     * 读取 GPU 验收日志。
     *
     * @param query 查询条件
     * @return 接口返回的文本及响应状态
     */
    @Operation(summary = "读取 GPU 验收日志")
    @PostMapping("/log")
    public ResponseData<String> log(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(worker.log(query.clusterId(), query.id()));
    }
}
