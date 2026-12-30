package com.coding.platformapi.services.validation;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.*;
import com.coding.common.security.RestrictedResourceAccess;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证更新工作负载时卷移除操作的约束。 */
class WorkloadVolumePolicyTest {
    private static WorkloadDTO workload() {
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
        return workload;
    }

    @Test void removalMustIncludeTheLastRestrictedVolumeAndCannotRelyOnTypeAlone() {
        WorkloadDTO workload = workload();
        PodSpecDTO pod = workload.getPodTemplate().getSpec();
        WorkloadValidator validator = new WorkloadValidator(mock(RestrictedResourceAccess.class));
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

    @Test
    void adminMayUseAllDirectVolumeTypesWithOneRoleLookup() {
        RestrictedResourceAccess access = mock();
        when(access.canManage()).thenReturn(true);
        WorkloadDTO workload = workload();
        PodSpecDTO pod = workload.getPodTemplate().getSpec();
        pod.setVolumes(List.of("hostPath", "nfs", "csi").stream().map(type -> {
            VolumeDTO volume = new VolumeDTO();
            volume.setName("data-" + type.toLowerCase(Locale.ROOT));
            volume.setType(type);
            return volume;
        }).toList());
        new WorkloadValidator(access).validate(workload);
        verify(access).canManage();
    }
}
