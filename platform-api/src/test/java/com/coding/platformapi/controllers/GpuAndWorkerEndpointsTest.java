package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.k8s.K8sWorkerExpansionClient;
import com.coding.platformapi.services.GpuValidationService;
import com.coding.platformapi.services.WorkerExpansionService;
import com.coding.platformapi.services.WorkloadGpuService;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 只替换执行面网关，验证经过 Service 后的调用路径和请求范围。 */
class GpuAndWorkerEndpointsTest {
    private final K8sServerGateway gateway = mock(K8sServerGateway.class);
    private final K8sComponentClient components = new K8sComponentClient(gateway);

    @Test
    void validationUsesGroupForRetestAndRecordForLog() {
        GpuValidationController controller = new GpuValidationController(new GpuValidationService(components));
        Query group = new Query("cluster", "group", null);
        Query record = new Query("cluster", null, "record");
        when(gateway.exchange(eq(HttpMethod.POST), eq("/components/gpu-validations/log"),
                isNull(), same(record), any())).thenReturn("validation output");

        controller.list(group);
        controller.retest(group);
        assertThat(controller.log(record).getData()).isEqualTo("validation output");

        verifyPost("/components/gpu-validations", group);
        verifyPost("/components/gpu-validations/retest", group);
        verifyPost("/components/gpu-validations/log", record);
    }

    @Test
    void workloadOptionsAndPreviewRetainTenantAndNamespace() {
        WorkloadGpuController controller = new WorkloadGpuController(new WorkloadGpuService(components));
        WorkloadDTO body = new WorkloadDTO();
        body.setClusterId("cluster");
        body.setTenantId("tenant");
        body.setNamespace("team");

        controller.options(body);
        controller.preview(body);

        verifyPost("/workloads/gpu-options", body);
        verifyPost("/workloads/gpu-preview", body);
        assertThat(body.getTenantId()).isEqualTo("tenant");
        assertThat(body.getNamespace()).isEqualTo("team");
    }

    @Test
    void expansionUsesClusterQueryForListAndRequestBodiesForActions() {
        WorkerExpansionService service = new WorkerExpansionService(new K8sWorkerExpansionClient(gateway));
        WorkerExpansionController controller = new WorkerExpansionController(service);
        WorkerExpansion.Host host = new WorkerExpansion.Host("worker", "192.0.2.1", "user", 22);
        WorkerExpansion.Request request = new WorkerExpansion.Request("cluster", List.of(host));
        WorkerExpansion.Target target = new WorkerExpansion.Target("cluster", "job");

        controller.create(request);
        controller.list("cluster");
        controller.recheck(target);
        controller.cancel(target);

        verifyPost("/nodes/expansion/create", request);
        verify(gateway).exchange(eq(HttpMethod.GET), eq("/nodes/expansion/list"),
                eq(Map.of("clusterId", "cluster")), isNull(), any());
        verifyPost("/nodes/expansion/recheck", target);
        verifyPost("/nodes/expansion/cancel", target);
    }

    private void verifyPost(String path, Object body) {
        verify(gateway).exchange(eq(HttpMethod.POST), eq(path), isNull(), same(body), any());
    }
}
