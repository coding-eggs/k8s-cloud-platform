package com.coding.platformapi.services.validation;

import com.coding.common.models.k8s.dto.ContainerDTO;
import com.coding.common.models.k8s.dto.ExecActionDTO;
import com.coding.common.models.k8s.dto.PodSpecDTO;
import com.coding.common.models.k8s.dto.PodTemplateDTO;
import com.coding.common.models.k8s.dto.ProbeDTO;
import com.coding.common.models.k8s.dto.TolerationDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.security.RestrictedResourceAccess;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 探针校验失败时，后续的容忍时间清理不能提前执行。 */
class WorkloadProbeValidationTest {
    @Test
    void checksThresholdBeforePeriodAndOnlyThenNormalizesTolerations() {
        WorkloadValidator validator = new WorkloadValidator(mock(RestrictedResourceAccess.class));
        ProbeDTO probe = new ProbeDTO();
        probe.setExec(new ExecActionDTO());
        probe.setSuccessThreshold(2);
        probe.setPeriodSeconds(0);
        ContainerDTO container = new ContainerDTO();
        container.setName("web");
        container.setImage("web:1");
        container.setLivenessProbe(probe);
        TolerationDTO toleration = new TolerationDTO();
        toleration.setOperator("Exists");
        toleration.setEffect("NoSchedule");
        toleration.setTolerationSeconds(20L);
        PodSpecDTO spec = new PodSpecDTO();
        spec.setContainers(List.of(container));
        spec.setTolerations(List.of(toleration));
        PodTemplateDTO template = new PodTemplateDTO();
        template.setSpec(spec);
        WorkloadDTO dto = new WorkloadDTO();
        dto.setName("web");
        dto.setKind("deployment");
        dto.setPodTemplate(template);

        assertThatThrownBy(() -> validator.validate(dto)).hasMessageContaining("livenessProbe.successThreshold");
        probe.setSuccessThreshold(1);
        assertThatThrownBy(() -> validator.validate(dto)).hasMessageContaining("livenessProbe.periodSeconds");
        assertThat(toleration.getTolerationSeconds()).isEqualTo(20L);
        probe.setPeriodSeconds(1);
        validator.validate(dto);
        assertThat(toleration.getTolerationSeconds()).isNull();
    }
}
