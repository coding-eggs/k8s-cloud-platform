package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.models.k8s.dto.PvcTemplateDTO;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.models.k8s.dto.ServicePortDTO;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.models.k8s.dto.WorkloadRevisionDTO;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sWorkloadClient;
import com.coding.platformapi.models.WorkloadImageRequest;
import com.coding.platformapi.models.WorkloadRollbackRequest;
import com.coding.platformapi.services.validation.WorkloadValidator;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 列表页三个行内动作的平台侧规则（mock client，不触网）。
 *
 * <p>钉的是"什么请求不该被放行"：空容器名/空镜像、缺版本号 —— 这些是发出去必然失败或必然误伤别人的写入，
 * 在本层拒掉而不是让它们走到 K8s。K8s 侧仍会再判一次容器是否真的存在（那边读的是线上对象，才是权威）。
 */
class WorkloadServiceActionsTest {

    private final K8sClient k8s = mock(K8sClient.class);
    private final K8sWorkloadClient workloadClient = mock(K8sWorkloadClient.class);
    private final WorkloadValidator validator = mock(WorkloadValidator.class);
    private final GatewayService gatewayService = mock(GatewayService.class);
    private final StorageClassService storage = mock(StorageClassService.class);
    private final WorkloadService svc = new WorkloadService(k8s, workloadClient, validator, gatewayService,
            mock(ComponentFeatureGuard.class), storage);

    @Test
    void newVolumeTemplatesCheckDefaultStorageButWorkloadsWithoutTemplatesDoNot() {
        WorkloadDTO workload = new WorkloadDTO();
        workload.setClusterId("c1");
        StorageClassProvisionerDTO sc = new StorageClassProvisionerDTO();
        sc.setName("custom");
        sc.setIsDefault(true);
        sc.setUnavailableReason("Longhorn 未安装");
        when(storage.provisioners("c1")).thenReturn(List.of(sc));
        workload.setVolumeClaimTemplates(List.of(new PvcTemplateDTO()));
        assertThatThrownBy(() -> svc.create(workload)).hasMessageContaining("Longhorn 未安装");
        verify(k8s, never()).create(any());
        workload.setVolumeClaimTemplates(null);
        svc.create(workload);
        verify(storage).provisioners("c1");
        verify(k8s).create(workload);
    }

    private WorkloadImageRequest imageRequest(String containerName, String image) {
        WorkloadImageRequest r = new WorkloadImageRequest();
        r.setTenantId("t1");
        r.setClusterId("c1");
        r.setNamespace("team-a");
        r.setContainerName(containerName);
        r.setImage(image);
        return r;
    }

    private WorkloadRollbackRequest rollbackRequest(Long revision) {
        WorkloadRollbackRequest r = new WorkloadRollbackRequest();
        r.setTenantId("t1");
        r.setClusterId("c1");
        r.setNamespace("team-a");
        r.setKind("statefulset");
        r.setUid("web-uid");
        r.setRevision(revision);
        return r;
    }

    @Test
    void update_image_rejects_blank_container_name() {
        assertThatThrownBy(() -> svc.updateImage("web", imageRequest("  ", "nginx:1.26")))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("容器名");

        verify(workloadClient, never()).updateImage(anyString(), any(), any(), any(), any(), any());
    }

    @Test
    void update_image_rejects_blank_image() {
        assertThatThrownBy(() -> svc.updateImage("web", imageRequest("app", " ")))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("镜像");

        verify(workloadClient, never()).updateImage(anyString(), any(), any(), any(), any(), any());
    }

    /** 镜像值两端空格是复制粘贴的常见产物，去掉再写（K8s 会因 'nginx:1.26 ' 报错或拉不到） */
    @Test
    void update_image_trims_image_value() {
        when(workloadClient.updateImage(anyString(), any(), any(), any(), any(), any())).thenReturn(new WorkloadDTO());

        svc.updateImage("web", imageRequest("app", " nginx:1.26 "));

        verify(workloadClient).updateImage("web", "t1", "c1", "team-a", "app", "nginx:1.26");
    }

    @Test
    void rollback_requires_revision() {
        assertThatThrownBy(() -> svc.rollback("web", rollbackRequest(null)))
                .isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("版本");

        verify(workloadClient, never()).rollback(anyString(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void rollback_passes_target_revision_through() {
        when(workloadClient.rollback(anyString(), any(), any(), any(), any(), any(), any()))
                .thenReturn(new WorkloadDTO());

        svc.rollback("web", rollbackRequest(3L));

        verify(workloadClient).rollback("web", "t1", "c1", "team-a", "statefulset", "web-uid", 3L);
    }

    @Test
    void revisions_returns_what_the_cluster_says() {
        WorkloadRevisionDTO r = new WorkloadRevisionDTO();
        r.setRevision(2L);
        when(workloadClient.revisions(anyString(), any(), any(), any(), any(), any())).thenReturn(List.of(r));

        assertThat(svc.revisions("web", "t1", "c1", "team-a", "statefulset", "web-uid"))
                .extracting(WorkloadRevisionDTO::getRevision)
                .containsExactly(2L);
    }

    /** 详情按完整选择器匹配，丢弃没有服务端口的条目，允许尚未分配 NodePort。 */
    @Test
    void detailKeepsValidServicePortsInOrder() {
        WorkloadDTO query = new WorkloadDTO();
        WorkloadDTO workload = new WorkloadDTO();
        workload.setSelector(Map.of("app", "api", "tier", "backend"));
        ServicePortDTO http = new ServicePortDTO();
        http.setPort(80);
        ServicePortDTO tls = new ServicePortDTO();
        tls.setPort(443);
        tls.setNodePort(31443);
        ServiceDTO matching = new ServiceDTO();
        matching.setName("web");
        matching.setSelector(Map.of("app", "api"));
        matching.setPorts(List.of(new ServicePortDTO(), http, tls));
        ServiceDTO other = new ServiceDTO();
        other.setSelector(Map.of("app", "api", "tier", "frontend"));
        other.setPorts(List.of(http));
        ServiceDTO empty = new ServiceDTO();
        empty.setSelector(Map.of("app", "api"));
        empty.setPorts(List.of(new ServicePortDTO()));
        when(k8s.get(query)).thenReturn(workload);
        when(k8s.list(any(ServiceDTO.class))).thenReturn(List.of(other, empty, matching));

        assertThat(svc.get(query).getExposedServices()).singleElement().satisfies(service -> {
            assertThat(service.getName()).isEqualTo("web");
            assertThat(service.getPorts()).extracting(WorkloadDTO.ExposedPort::getPort).containsExactly(80, 443);
            assertThat(service.getPorts()).extracting(WorkloadDTO.ExposedPort::getNodePort).containsExactly(null, 31443);
        });
    }
}
