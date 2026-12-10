package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.GpuValidationWorker;
import lombok.RequiredArgsConstructor;
import java.util.List;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/components/gpu-validations")
@RequiredArgsConstructor
public class GpuValidationController implements AccessBoundaryAware {
    private final ResourceAccessResolver access;
    private final GpuValidationWorker worker;

    @Override public AccessBoundary accessBoundary() { return AccessBoundary.PLATFORM; }

    @PostMapping
    public ResponseData<List<GpuValidationView>> list(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(worker.list(query.clusterId(), query.groupKey()));
    }

    @PostMapping("/retest")
    public ResponseData<GpuValidationView> retest(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(worker.retest(query.clusterId(), query.groupKey()));
    }

    @PostMapping("/log")
    public ResponseData<String> log(@RequestBody Query query) {
        access.assertClusterAccess(query.clusterId());
        return new ResponseData<>(worker.log(query.clusterId(), query.id()));
    }
}
