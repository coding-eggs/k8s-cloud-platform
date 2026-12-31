package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 分块读取失败只影响对应区块，区分成功的空列表和不可读资源。 */
class MiddlewareInstanceDetailsTest {
    @Test
    void warningsKeepSectionNamesAndPermissionsWithoutTechnicalMessages() {
        KubernetesClient client = mock(KubernetesClient.class);
        when(client.pods()).thenThrow(new IllegalStateException("secret-marker"));
        when(client.services()).thenThrow(new IllegalArgumentException());
        when(client.apps()).thenThrow(new IllegalStateException("secret-marker"));
        when(client.secrets()).thenThrow(new KubernetesClientException("secret-marker", 403, null));
        when(client.v1()).thenThrow(new IllegalStateException("secret-marker"));
        MiddlewareDetailRequestDTO request = new MiddlewareDetailRequestDTO();
        request.setName("demo");
        request.setNamespace("shop");
        MiddlewareInstanceLiveDTO live = new MiddlewareInstanceLiveDTO();
        live.setWarnings(new ArrayList<>());

        MiddlewareInstanceDetails.read(client, request, live, "app=demo", List::of, null);
        assertThat(live.getPvcs()).isEmpty();
        assertThat(live.getSecrets()).isNull();
        assertThat(live.getWarnings()).hasSize(5)
                .allSatisfy(warning -> assertThat(warning).doesNotContain("secret-marker", "Exception"));
        assertThat(String.join(" ", live.getWarnings())).contains("Pod", "Service", "工作负载", "Secret", "权限", "事件");

        live.getWarnings().clear();
        MiddlewareInstanceDetails.read(client, request, live, "app=demo", () -> {
            throw new IllegalStateException("secret-marker");
        }, null);
        assertThat(live.getWarnings()).hasSize(6).anySatisfy(warning ->
                assertThat(warning).contains("PVC").doesNotContain("secret-marker"));
    }
}
