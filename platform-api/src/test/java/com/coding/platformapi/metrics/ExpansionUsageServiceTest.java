package com.coding.platformapi.metrics;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.NamespaceRequestMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.services.NamespaceStatService;
import java.util.List;
import java.util.regex.Matcher;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import java.util.regex.Pattern;
import static com.coding.platformapi.metrics.ExpansionUsageService.Part.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证扩容查询对不同集群同名命名空间的区分。 */
class ExpansionUsageServiceTest {
    final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    final NamespaceRequestMapper requests = mock(NamespaceRequestMapper.class);
    final AuthContext auth = mock(AuthContext.class);
    final K8sClusterMapper clusters = mock(K8sClusterMapper.class);
    final NamespaceStatService stats = mock(NamespaceStatService.class);
    final ThanosQueryClient thanos = mock(ThanosQueryClient.class);
    final ExpansionUsageService service = new ExpansionUsageService(allocations, requests, auth, clusters, stats, thanos);

    PlatformTenantNamespace allocation(String id, String tenant, String clusterId) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId(id);
        row.setTenantId(tenant);
        row.setNamespace("shared");
        row.setClusterId(clusterId);
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterName(clusterId);
        when(clusters.selectByPrimaryKey(clusterId)).thenReturn(cluster);
        when(allocations.selectByPrimaryKey(id)).thenReturn(row);
        when(allocations.selectByTenantClusterNs(tenant, clusterId, "shared")).thenReturn(row);
        return row;
    }

    @Test void sameNamedNamespaceInOtherClusterIsNeverSelected() {
        allocation("mine","tenant-a","cluster-a");
        allocation("other","tenant-b","cluster-b");
        when(auth.hatTenantId()).thenReturn("tenant-a");
        assertEquals(10013, assertThrows(CloudPlatformException.class, () -> service.tenant("other", HISTORY)).getCode());
        verifyNoInteractions(thanos);
        ExpansionUsage.History empty = service.tenant("mine", HISTORY).history();
        assertEquals(337, empty.expected());
        assertNull(empty.cpu().peak());
        ArgumentCaptor<String> query = ArgumentCaptor.forClass(String.class);
        verify(thanos).queryCompleteRange(query.capture(), anyLong(), anyLong(), eq(1800), eq(ExpansionUsage.Labels.class));
        Matcher selectors = Pattern.compile("\\{([^}]*)}").matcher(query.getValue());
        int count = 0;
        while (selectors.find()) {
            assertTrue(selectors.group(1).contains("cluster_name=\"cluster-a\",namespace=\"shared\""));
            count++;
        }
        assertEquals(9, count);
        for (String metric : List.of("container_cpu_usage_seconds_total", "container_memory_working_set_bytes")) {
            assertTrue(query.getValue().contains(metric + "{cluster_name=\"cluster-a\",namespace=\"shared\",container=\"\",pod!=\"\"}"));
        }
    }

    @Test void ambiguousClusterLabelBlocksHistoryWhileCurrentQuotaRemainsAvailable() {
        allocation("mine","t","cluster-a");
        when(auth.hatTenantId()).thenReturn("t");
        when(clusters.hasOverlappingMetricName(eq("cluster-a"), eq("cluster-a"), any())).thenReturn(true);
        assertThrows(CloudPlatformException.class, () -> service.tenant("mine", HISTORY));
        NamespaceSnapshotDTO snapshot = new NamespaceSnapshotDTO();
        snapshot.setStat(new NamespaceStatDTO());
        when(stats.rowForAllocation("mine","t","cluster-a","shared")).thenReturn(snapshot);
        assertSame(snapshot.getStat(), service.tenant("mine", CURRENT).current());
        verifyNoInteractions(thanos);
    }

    @Test void expiredAllocationCannotReadHistoryOrCachedCurrentStats() {
        allocation("mine","t","a");
        when(auth.hatTenantId()).thenReturn("t");
        when(allocations.selectByTenantClusterNs("t","a","shared")).thenReturn(null);
        assertThrows(CloudPlatformException.class, () -> service.tenant("mine", HISTORY));
        assertThrows(CloudPlatformException.class, () -> service.tenant("mine", CURRENT));
        verifyNoInteractions(thanos, stats);
    }

    @Test void reviewRequiresPlatformIdentityAndOriginalAllocationScope() {
        PlatformTenantNamespace row = allocation("a","t","cluster-a");
        NamespaceRequest request = new NamespaceRequest();
        request.setKind("EXPAND");
        request.setTenantId("t");
        request.setAllocationId("a");
        request.setNamespace("shared");
        request.setClusterId("cluster-a");
        when(requests.findForComparison("r")).thenReturn(request);
        assertThrows(CloudPlatformException.class, () -> service.review("r", CURRENT));
        when(auth.isPlatformSide()).thenReturn(true);
        when(stats.rowForAllocation("a",null,"cluster-a","shared")).thenReturn(new NamespaceSnapshotDTO());
        service.review("r", CURRENT);
        verify(stats).rowForAllocation("a",null,"cluster-a","shared");
        row.setClusterId("cluster-b");
        assertThrows(CloudPlatformException.class, () -> service.review("r", HISTORY));
        verifyNoInteractions(thanos);
    }

    @Test void missingIdsReturnBusinessErrorsForCurrentAndHistory() {
        when(auth.hatTenantId()).thenReturn("tenant-a");
        when(auth.isPlatformSide()).thenReturn(true);
        for (ExpansionUsageService.Part part : ExpansionUsageService.Part.values()) {
            CloudPlatformException missingAllocation =
                    assertThrows(CloudPlatformException.class, () -> service.tenant("gone", part));
            assertEquals(10013, missingAllocation.getCode());
            CloudPlatformException missingRequest =
                    assertThrows(CloudPlatformException.class, () -> service.review("gone", part));
            assertEquals(10002, missingRequest.getCode());
            assertEquals("扩容申请不存在", missingRequest.getMessage());
        }
        verifyNoInteractions(stats, thanos);
    }
}
