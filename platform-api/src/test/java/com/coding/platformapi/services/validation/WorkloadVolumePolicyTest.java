package com.coding.platformapi.services.validation;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

class WorkloadVolumePolicyTest {
    @Test void removalMustIncludeTheLastRestrictedVolumeAndCannotRelyOnTypeAlone() {
        var pod = new PodSpecDTO();
        var main = new ContainerDTO();
        main.setName("main");
        main.setImage("example:v1");
        pod.setContainers(List.of(main));
        var template = new PodTemplateDTO();
        template.setSpec(pod);
        var workload = new WorkloadDTO();
        workload.setName("demo");
        workload.setNamespace("demo");
        workload.setKind("deployment");
        workload.setReplicas(1);
        workload.setPodTemplate(template);

        var validator = new WorkloadValidator();
        var allowed = new VolumeDTO();
        allowed.setType("emptyDir");
        allowed.setName("temp");
        var restricted = new VolumeDTO();
        restricted.setName("data");
        pod.setVolumes(List.of(allowed, restricted));
        for (String type : List.of("hostPath", "nfs", "csi")) {
            restricted.setType(type);
            assertThatThrownBy(() -> validator.validate(workload)).isInstanceOf(CloudPlatformException.class)
                    .hasMessageContaining("volumes[data]." + type);
        }
        restricted.setType("emptyDir");
        restricted.setNfs(new NfsVolumeDTO());
        assertThatThrownBy(() -> validator.validate(workload)).hasMessageContaining("volumes[data].nfs");
        pod.setVolumes(List.of(allowed));
        assertThatCode(() -> validator.validate(workload)).doesNotThrowAnyException();
    }
}
