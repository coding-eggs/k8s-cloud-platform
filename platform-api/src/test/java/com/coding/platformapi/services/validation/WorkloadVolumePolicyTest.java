package com.coding.platformapi.services.validation;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.*;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.*;

/** 验证更新工作负载时卷移除操作的约束。 */
class WorkloadVolumePolicyTest {
    @Test void removalMustIncludeTheLastRestrictedVolumeAndCannotRelyOnTypeAlone() {
        PodSpecDTO pod = new PodSpecDTO();
        ContainerDTO main = new ContainerDTO();
        main.setName("main");
        main.setImage("example:v1");
        pod.setContainers(List.of(main));
        PodTemplateDTO template = new PodTemplateDTO();
        template.setSpec(pod);
        WorkloadDTO workload = new WorkloadDTO();
        workload.setName("demo");
        workload.setNamespace("demo");
        workload.setKind("deployment");
        workload.setReplicas(1);
        workload.setPodTemplate(template);

        WorkloadValidator validator = new WorkloadValidator();
        VolumeDTO allowed = new VolumeDTO();
        allowed.setType("emptyDir");
        allowed.setName("temp");
        VolumeDTO restricted = new VolumeDTO();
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
