package com.coding.platformapi.services.validation;

import com.coding.common.models.k8s.dto.ContainerDTO;
import com.coding.common.models.k8s.dto.PodSpecDTO;
import com.coding.common.models.k8s.dto.PodTemplateDTO;
import com.coding.common.models.k8s.dto.PvcTemplateDTO;
import com.coding.common.models.k8s.dto.VolumeMountDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.security.RestrictedResourceAccess;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 校验普通容器与初始化容器共享的卷名、声明模板及错误顺序。 */
class WorkloadMountValidationTest {
    private final WorkloadValidator validator = new WorkloadValidator(mock(RestrictedResourceAccess.class));

    private WorkloadDTO workload(String volume) {
        ContainerDTO main = new ContainerDTO();
        main.setName("web");
        main.setImage("web:v1");
        ContainerDTO init = new ContainerDTO();
        init.setName("init");
        init.setImage("init:v1");
        VolumeMountDTO mount = new VolumeMountDTO();
        mount.setName(volume);
        mount.setMountPath("/data");
        init.setVolumeMounts(List.of(mount));
        PodSpecDTO spec = new PodSpecDTO();
        spec.setContainers(List.of(main));
        spec.setInitContainers(List.of(init));
        PodTemplateDTO template = new PodTemplateDTO();
        template.setSpec(spec);
        PvcTemplateDTO claim = new PvcTemplateDTO();
        claim.setName("data");
        WorkloadDTO dto = new WorkloadDTO();
        dto.setKind("statefulset");
        dto.setName("web");
        dto.setPodTemplate(template);
        dto.setVolumeClaimTemplates(List.of(claim));
        return dto;
    }

    @Test
    void onlyStatefulSetsCanUseTemplatesAndInitMountsCount() {
        WorkloadDTO workload = workload("data");
        assertThatCode(() -> validator.validate(workload)).doesNotThrowAnyException();
        workload.setKind("deployment");
        assertThatThrownBy(() -> validator.validate(workload)).hasMessageContaining("未在 volumes 中定义");
    }

    @Test
    void invalidMountFailsBeforeMissingTemplateReference() {
        assertThatThrownBy(() -> validator.validate(workload(" "))).hasMessageContaining("未命名卷挂载");
        assertThatThrownBy(() -> validator.validate(workload("unknown"))).hasMessageContaining("未在 volumes 中定义");
        WorkloadDTO unused = workload("data");
        unused.getPodTemplate().getSpec().setInitContainers(List.of());
        assertThatThrownBy(() -> validator.validate(unused)).hasMessageContaining("需至少一个容器");
    }
}
