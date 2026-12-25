package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.api.model.APIResourceBuilder;
import io.fabric8.kubernetes.api.model.APIResourceListBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * {@code POST /volumesnapshotclasses/options}：租户创建/恢复快照前要知道快照类，但 /volumesnapshotclasses/** 是
 * PLATFORM 边界，所以走这条 UPSTREAM 窄投影。钉住三件事：不回 parameters、CRD 缺失不当错误、其它失败不吞。
 */
class VolumeSnapshotClassOptionsRouteTest {

    private static final String API = "snapshot.storage.k8s.io/v1";
    private static final String CLASSES = "volumesnapshotclasses";
    private static final String CONTENTS = "volumesnapshotcontents";
    private static final String SNAPSHOTS = "volumesnapshots";

    private final KubernetesOperationsFactory factory = mock(KubernetesOperationsFactory.class);
    private final ResourceAccessResolver resolver = mock(ResourceAccessResolver.class);
    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    private final KubernetesClient client = mock(KubernetesClient.class);
    private final VolumeSnapshotClassOptionsController controller =
            new VolumeSnapshotClassOptionsController(factory, resolver, clients);

    @SuppressWarnings("unchecked")
    private final ClusterOperations<VolumeSnapshotClassDTO> ops = mock(ClusterOperations.class);

    private MockMvc mvc() {
        when(clients.getAdminClient("c1")).thenReturn(client);
        when(factory.<VolumeSnapshotClassDTO>getClusterOperation(ResourceType.VOLUME_SNAPSHOT_CLASS, "c1"))
                .thenReturn(ops);
        return MockMvcBuilders.standaloneSetup(
                controller,
                new VolumeSnapshotClassController(factory, resolver)
        ).build();
    }

    private static final String BODY = "{\"clusterId\":\"c1\"}";

    private void serve(String... names) {
        when(client.getApiResources(API)).thenReturn(new APIResourceListBuilder()
                .withGroupVersion(API)
                .withResources(List.of(names).stream().map(s -> new APIResourceBuilder().withName(s).build()).toList())
                .build());
    }

    @Test
    void discoveryOnlyProjectsKnownResourcesWithoutListingObjects() throws Exception {
        serve(SNAPSHOTS, "volumesnapshots/status", "unrelated", CLASSES, CONTENTS, CLASSES);
        mvc().perform(post("/volumesnapshotclasses/discovery").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.length()").value(3))
                .andExpect(jsonPath("$.data[0]").value(CLASSES))
                .andExpect(jsonPath("$.data[1]").value(CONTENTS))
                .andExpect(jsonPath("$.data[2]").value(SNAPSHOTS));
        verify(resolver).assertClusterAccess("c1");
        verifyNoInteractions(factory, ops);
    }

    @Test
    void partialInstallationWithoutClassesPreservesOtherResources() throws Exception {
        serve(CONTENTS, SNAPSHOTS);
        mvc().perform(post("/volumesnapshotclasses/options").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.crdInstalled").value(false))
                .andExpect(jsonPath("$.data.classes").isEmpty())
                .andExpect(jsonPath("$.data.servedResources.length()").value(2))
                .andExpect(jsonPath("$.data.servedResources[0]").value(CONTENTS))
                .andExpect(jsonPath("$.data.servedResources[1]").value(SNAPSHOTS));
        verifyNoInteractions(factory, ops);
    }

    @Test
    void discoveryHandlesBothFabric8FormsOfMissingApiGroup() throws Exception {
        when(client.getApiResources(API)).thenReturn(null)
                .thenThrow(new KubernetesClientException("not found", 404, null));
        MockMvc mvc = mvc();
        mvc.perform(post("/volumesnapshotclasses/discovery").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(jsonPath("$.data").isEmpty());
        mvc.perform(post("/volumesnapshotclasses/options").contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(jsonPath("$.data.crdInstalled").value(false))
                .andExpect(jsonPath("$.data.servedResources").isEmpty());
        verifyNoInteractions(factory, ops);
    }

    @ParameterizedTest
    @ValueSource(ints = {403, 503})
    void discoveryFailuresPropagateWithoutLookingLikeMissingCrds(int status) {
        KubernetesClientException failure = new KubernetesClientException("probe failed", status, null);
        when(client.getApiResources(API)).thenThrow(failure);
        MockMvc mvc = mvc();
        for (String endpoint : List.of("options", "discovery")) {
            assertThatThrownBy(() -> mvc.perform(post("/volumesnapshotclasses/" + endpoint)
                    .contentType(MediaType.APPLICATION_JSON).content(BODY))).hasRootCause(failure);
        }
        verifyNoInteractions(factory, ops);
    }

    @Test
    void accessChecksPrecedeBothAdminLookups() {
        IllegalStateException denied = new IllegalStateException("access denied");
        doThrow(denied).when(resolver).assertClusterAccess("c1");
        MockMvc mvc = mvc();
        for (String endpoint : List.of("options", "discovery")) {
            assertThatThrownBy(() -> mvc.perform(post("/volumesnapshotclasses/" + endpoint)
                    .contentType(MediaType.APPLICATION_JSON).content(BODY))).hasRootCause(denied);
        }
        verifyNoInteractions(clients, client, factory, ops);
    }

    @Test
    void optionsNeverExposeParameters() throws Exception {
        serve(CLASSES);
        VolumeSnapshotClassDTO cls = new VolumeSnapshotClassDTO();
        cls.setName("nfs-csi-snapclass");
        cls.setDriver("nfs.csi.k8s.io");
        cls.setDeletionPolicy("Delete");
        cls.setIsDefault(true);
        cls.setParameters(Map.of("csi.storage.k8s.io/snapshotter-secret-name", "s"));
        when(ops.list(any(), any())).thenReturn(List.of(cls));

        mvc().perform(post("/volumesnapshotclasses/options")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.crdInstalled").value(true))
                .andExpect(jsonPath("$.data.servedResources.length()").value(1))
                .andExpect(jsonPath("$.data.servedResources[0]").value(CLASSES))
                .andExpect(jsonPath("$.data.classes[0].name").value("nfs-csi-snapclass"))
                .andExpect(jsonPath("$.data.classes[0].driver").value("nfs.csi.k8s.io"))
                .andExpect(jsonPath("$.data.classes[0].deletionPolicy").value("Delete"))
                .andExpect(jsonPath("$.data.classes[0].isDefault").value(true))
                .andExpect(jsonPath("$.data.classes[0].parameters").doesNotExist());
        verify(resolver).assertClusterAccess("c1");
    }

    @Test
    void disappearingClassCrdDoesNotEraseOtherResources() throws Exception {
        serve(CLASSES, SNAPSHOTS);
        when(ops.list(any(), any())).thenThrow(new KubernetesClientException("not found", 404, null));

        mvc().perform(post("/volumesnapshotclasses/options")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.crdInstalled").value(false))
                .andExpect(jsonPath("$.data.servedResources.length()").value(1))
                .andExpect(jsonPath("$.data.servedResources[0]").value(SNAPSHOTS))
                .andExpect(jsonPath("$.data.classes").isEmpty());
    }

    @Test
    void otherFailuresPropagate() {
        serve(CLASSES);
        when(ops.list(any(), any())).thenThrow(new KubernetesClientException("boom", 500, null));
        MockMvc mvc = mvc();

        // standalone MockMvc 没有全局异常处理器：未被吞的异常会直接抛出来
        assertThatThrownBy(() -> mvc.perform(post("/volumesnapshotclasses/options")
                        .contentType(MediaType.APPLICATION_JSON).content(BODY)))
                .hasRootCauseInstanceOf(KubernetesClientException.class);
    }

    @Test
    void boundaryIsUpstream() {
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.UPSTREAM);
    }
}
