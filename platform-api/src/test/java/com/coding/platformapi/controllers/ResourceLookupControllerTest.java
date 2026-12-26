package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ResourceSearch.Hit;
import com.coding.common.models.k8s.dto.ResourceSearch.Query;
import com.coding.common.models.k8s.dto.ResourceSearch.Results;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.k8s.K8sResourceLookupClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.services.ResourceLookupService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JavaType;

import java.util.List;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 从三个检索入口验证租户范围、结果合并和执行面请求，隔离数据库与远端集群。 */
class ResourceLookupControllerTest {
    private static final Query QUERY = new Query("c", "requested", null, " App ", "ignored");
    private static final String PATH = "/resource-lookup/names";
    private final AuthContext auth = mock(AuthContext.class);
    private final PlatformTenantNamespaceMapper spaces = mock(PlatformTenantNamespaceMapper.class);
    private final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    private final K8sServerGateway gateway = mock(K8sServerGateway.class);
    private final JavaType type = mock(JavaType.class);
    private final ResourceLookupController controller = new ResourceLookupController(
            new ResourceLookupService(auth, spaces, apps, new K8sResourceLookupClient(gateway)));

    @BeforeEach
    void tenantView() {
        when(auth.hatTenantId()).thenReturn("current");
        when(auth.effectiveTenantId("requested")).thenCallRealMethod();
        when(gateway.responseType(Results.class)).thenReturn(type);
    }

    @Test
    void missingIdentityAndInvalidSearchFailBeforeAnyLookup() {
        when(auth.hatTenantId()).thenReturn(null);
        assertThatThrownBy(() -> controller.pods(QUERY)).isInstanceOf(IllegalArgumentException.class)
                .hasMessage("请选择租户");
        assertThatThrownBy(() -> controller.applications(new Query("c", "requested", null, " ", null)))
                .hasMessage("请选择集群并输入资源名称");
        verifyNoInteractions(apps, spaces, gateway);
    }

    @Test
    void applicationsUseTheCurrentTenantAndCapSortedResultsAtTwenty() {
        List<PlatformApplication> matches = IntStream.rangeClosed(0, 20).mapToObj(index -> {
            PlatformApplication app = new PlatformApplication();
            app.setId("id-" + index);
            app.setName(index == 20 ? "app" : "app-" + index);
            app.setNamespace("space");
            return app;
        }).toList();
        when(apps.searchActive("current", "c", null, "app")).thenReturn(matches);

        Results result = controller.applications(QUERY).getData();

        assertThat(result.hits()).hasSize(20).first().isEqualTo(new Hit("app", "Application", "space", "id-20"));
        assertThat(result.truncated()).isTrue();
        assertThat(result.partial()).isFalse();
        verifyNoInteractions(spaces, gateway);
    }

    @Test
    void unallocatedNamespaceReturnsEmptyWithoutCallingTheCluster() {
        when(spaces.listByTenantAndCluster("current", "c")).thenReturn(List.of(space("allowed")));
        Query request = new Query("c", "requested", "other", "App", "Workload");
        assertThat(controller.pods(request).getData()).isEqualTo(new Results(List.of(), false, false));
        verifyNoInteractions(gateway);
    }

    @Test
    void podLookupKeepsSuccessfulResultsAndUpstreamTruncationAfterFailure() {
        when(spaces.listByTenantAndCluster("current", "c")).thenReturn(List.of(space("b"), space("a"), space("a")));
        Hit hit = new Hit("app", "Pod", "b", null);
        when(gateway.exchange(eq(HttpMethod.POST), eq(PATH), isNull(), any(Query.class), eq(type)))
                .thenThrow(new IllegalStateException("unavailable")).thenReturn(new Results(List.of(hit), true, false));

        assertThat(controller.pods(QUERY).getData()).isEqualTo(new Results(List.of(hit), true, true));
        ArgumentCaptor<Query> queries = ArgumentCaptor.forClass(Query.class);
        verify(gateway, times(2)).exchange(eq(HttpMethod.POST), eq(PATH), isNull(), queries.capture(), eq(type));
        assertThat(queries.getAllValues()).containsExactly(new Query("c", "current", "a", "app", "Pod"),
                new Query("c", "current", "b", "app", "Pod"));
    }

    @Test
    void platformWorkloadLookupUsesRequestedTenantAndStopsAfterTwelveNamespaces() {
        when(auth.hatTenantId()).thenReturn(null);
        when(auth.isPlatformSide()).thenReturn(true);
        when(spaces.listByTenantAndCluster("requested", "c")).thenReturn(IntStream.rangeClosed(1, 13)
                .mapToObj(i -> space("ns-" + i)).toList());
        when(gateway.exchange(eq(HttpMethod.POST), eq(PATH), isNull(), any(Query.class), eq(type)))
                .thenReturn(new Results(List.of(), false, false));

        assertThat(controller.workloads(QUERY).getData()).isEqualTo(new Results(List.of(), true, false));
        ArgumentCaptor<Query> queries = ArgumentCaptor.forClass(Query.class);
        verify(gateway, times(12)).exchange(eq(HttpMethod.POST), eq(PATH), isNull(), queries.capture(), eq(type));
        assertThat(queries.getAllValues()).allSatisfy(query -> {
            assertThat(query.tenantId()).isEqualTo("requested");
            assertThat(query.kind()).isEqualTo("Workload");
        });
    }

    private static PlatformTenantNamespace space(String name) {
        PlatformTenantNamespace allocation = new PlatformTenantNamespace();
        allocation.setNamespace(name);
        return allocation;
    }
}
