package com.coding.platformapi.services.validation;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.*;
import com.coding.common.security.RestrictedResourceAccess;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

/** 验证主容器与初始化容器的 GPU 配置校验。 */
class WorkloadValidatorGpuTest {
    private final WorkloadValidator validator = new WorkloadValidator(mock(RestrictedResourceAccess.class));
    private static final String GPU = "deviceclass.resource.kubernetes.io/rtx-4090-24gb";

    @Test
    void identifiesInvalidMainAndInitContainers() {
        for (boolean init : List.of(true, false)) {
            for (List<String> values : List.of(List.of("", "1.5"), List.of("1", ""), List.of("1", "2"),
                    List.of("", "-1"), List.of("", "0"), List.of("0", "1"))) {
                WorkloadDTO workload = workload(values.get(0), values.get(1), init);
                assertThatThrownBy(() -> validator.validate(workload))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("worker").hasMessageContaining(GPU);
            }
        }
    }

    @Test
    void acceptsWholeLimitsAndPreservesOtherResources() {
        for (String request : List.of("", "2.00")) {
            WorkloadDTO workload = workload(request, "2", true);
            ResourcesDTO resources = workload.getPodTemplate().getSpec().getInitContainers().getFirst().getResources();
            resources.setLimits(Map.of(GPU, new BigDecimal("2"), "example.com/fpga", BigDecimal.ONE));
            assertThatCode(() -> validator.validate(workload)).doesNotThrowAnyException();
            assertThat(resources.getLimits()).containsEntry("example.com/fpga", BigDecimal.ONE);
        }
    }

    private WorkloadDTO workload(String request, String limit, boolean init) {
        ResourcesDTO resources = new ResourcesDTO();
        if (!request.isEmpty()) {
            resources.setRequests(Map.of(GPU, new BigDecimal(request)));
        }
        if (!limit.isEmpty()) {
            resources.setLimits(Map.of(GPU, new BigDecimal(limit)));
        }
        ContainerDTO worker = new ContainerDTO();
        worker.setName("worker");
        worker.setResources(resources);
        ContainerDTO main = new ContainerDTO();
        main.setName("main");
        PodSpecDTO spec = new PodSpecDTO();
        spec.setContainers(List.of(init ? main : worker));
        if (init) {
            spec.setInitContainers(List.of(worker));
        }
        spec.setNodeSelector(Map.of("example.com/zone", "east"));
        PodTemplateDTO template = new PodTemplateDTO();
        template.setSpec(spec);
        WorkloadDTO workload = new WorkloadDTO();
        workload.setKind("deployment");
        workload.setPodTemplate(template);
        return workload;
    }
}
