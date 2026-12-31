package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.WorkloadProbeResultDTO;
import com.coding.common.models.k8s.dto.WorkloadProbeTargetDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.constants.ProbeNamespaces;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.platformapi.components.ClusterComponentCatalog;
import com.coding.platformapi.components.ComponentDef;
import com.coding.platformapi.components.ComponentProbe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerUnauthorizedException;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.registry.HarborInstallLocator;
import org.assertj.core.api.Assertions;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.models.ComponentReleaseDTO;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.EditableFieldDTO;
import com.coding.platformapi.models.TempoStorageConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Objects;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.ToIntFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 四态合成的口径 + 两投影 + 缓存。
 *
 * <p>最要紧的一条：<b>探测失败是 UNKNOWN，不是 NOT_INSTALLED</b>。把"不知道"说成"没装"
 * 是本仓修过一次的坑（{@code MeshStatusDTO}「未探测」）。
 */
class ClusterComponentServiceTest {

    /** 默认能力组：非空（否则全 UNKNOWN），但**不含** metrics.k8s.io / gateway group —— 让"没命中"真的是没命中 */
    private static final Map<String, List<String>> DEFAULT_GROUPS = Map.of(
            "networking.istio.io", List.of("v1"),
            "projectcalico.org", List.of("v3"), "crd.projectcalico.org", List.of("v1"));

    @Test
    void unauthenticatedProbeDoesNotPoisonTheNextRegistryCheck() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any()))
                .thenThrow(new K8sServerUnauthorizedException(4003, "未登录"))
                .thenAnswer(inv -> replicaResults(inv.getArgument(1), p -> 1, 1));
        ClusterComponentService service = managementWith(client);

        Assertions.assertThatThrownBy(() -> service.localRegistryFlag("c1"))
                .isInstanceOf(K8sServerUnauthorizedException.class);
        assertThat(service.localRegistryFlag("c1").available()).isTrue();
        assertThat(service.localRegistryFlag("c1").available()).isTrue();
        verify(client, times(2)).probe(eq("c1"), any());
    }

    @Test
    void refreshOnlyProbesComponentsAndPopulatesTheStatusCache() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        RedisJsonCache cache = mock(RedisJsonCache.class);
        ClusterComponentService service = new ClusterComponentService(new ClusterComponentCatalog(), capability(DEFAULT_GROUPS),
                client, cache, profileService(), new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        when(cache.beginSample(anyString(), Mockito.anyLong(), any())).thenReturn(123L);
        service.refresh("c1");
        verify(cache).publishSample(eq("cluster:components:v5:{c1}:1"), eq(123L),
                ArgumentMatchers.<ClusterComponentService.StatusSnapshot>argThat(
                        sample -> sample.sampledAt() == 123 && !sample.statuses().isEmpty()), eq(Duration.ofSeconds(45)));
        verify(client).probe(eq("c1"), any());
        verifyNoMoreInteractions(client);
    }

    @Test
    void unauthorizedRefreshLeavesSharedStatusAndVersionHistoryUntouched() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        K8sServerUnauthorizedException denied = new K8sServerUnauthorizedException(4003, "未登录");
        when(client.probe(eq("c1"), any())).thenThrow(denied);
        ClusterService clusters = profileService();
        RedisJsonCache cache = mock(RedisJsonCache.class);
        ClusterComponentService service = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache, clusters, new ComponentRecipeCatalog(),
                operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        // 刷新会绕过读缓存。当前请求失去身份时，既不能覆写共享结果，也不能保存版本。
        Assertions.assertThatThrownBy(() -> service.refresh("c1")).isSameAs(denied);
        verify(cache, Mockito.never()).publishSample(anyString(), Mockito.anyLong(), any(), any());
        verify(clusters, Mockito.never()).saveProbedVersions(anyString(), Mockito.anyLong(), Mockito.anyLong(), any());
    }

    @Test
    void oneBatchKeepsBothIstioCandidatesAndSeparatesTheGatewayFromTheControlPlane() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenAnswer(inv -> {
            List<WorkloadProbeTargetDTO> targets = inv.getArgument(1);
            // 同一命名空间的三个 Deployment 分别为主候选、备用候选和独立的路由依赖。
            assertThat(targets).filteredOn(t -> "istio-system".equals(t.getNamespace())
                            && "deployment".equals(t.getKind()))
                    .extracting(WorkloadProbeTargetDTO::getImageRepo, WorkloadProbeTargetDTO::getName)
                    .containsExactly(Assertions.tuple("istio.io/release/pilot", "istiod"),
                            Assertions.tuple("istio/pilot", null), Assertions.tuple(null, "external-gateway"));
            List<WorkloadProbeResultDTO> results = replicaResults(targets,
                    p -> "external-gateway".equals(p.name()) ? 0 : 1, 1);
            results.stream().filter(r -> "istiod".equals(r.getName())).forEach(r -> r.setFound(false));
            return results;
        });

        ComponentStatusDTO istio = find(managementWith(client).status("c1"), "istio");
        assertThat(istio.getState()).isEqualTo(ClusterComponentService.HEALTHY);
        assertThat(istio.getWorkloadName()).isEqualTo("controller");
        assertThat(istio.getFeatureBlocks()).containsOnlyKeys(ClusterComponentService.HARBOR_ROUTE);
        verify(client).probe(eq("c1"), any());
    }

    @Test
    void nullEntriesOnlyAffectTheirOwnTargetsAndPreserveTheFirstFeatureFailure() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenAnswer(inv -> {
            // ztunnel 无返回且 CNI 未就绪。缺失项占用自己的位置，后续覆盖告警仍属于各自组件。
            List<WorkloadProbeResultDTO> replies = replicaResults(inv.getArgument(1),
                    p -> "istio-cni-node".equals(p.name()) || "csi-nfs-node".equals(p.name()) ? 0 : 1, 1);
            return replies.stream().map(r -> switch (r.getName()) {
                case "metrics-server", "ztunnel", "tigera-operator", "platform-kps-prometheus-node-exporter" -> null;
                default -> r;
            }).toList();
        });

        List<ComponentStatusDTO> rows = managementWith(client).status("c1");
        assertThat(find(rows, "metrics-server").getState()).isEqualTo(ClusterComponentService.UNKNOWN);
        ComponentStatusDTO prometheus = find(rows, "prometheus-operator");
        assertThat(prometheus.getState()).isEqualTo(ClusterComponentService.HEALTHY);
        assertThat(prometheus.getFeatureWarnings()).isEmpty();
        assertThat(find(rows, "istio").getFeatureBlocks().get("ambient-mesh")).contains("ztunnel", "暂时无法获取");
        assertThat(find(rows, "calico").getFeatureWarning()).contains("Tigera Operator状态未知");
        ComponentStatusDTO nfs = find(rows, "csi-driver-nfs");
        assertThat(nfs.getFeatureWarnings().get("volume-snapshot")).contains("NFS CSI 节点插件", "0/1");
        assertThat(nfs.getFeatureBlocks()).isEmpty();
    }

    @Test
    void truncatedBatchKeepsCompletedChecksAndAppliesEachMissingResultsOwnPolicy() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenAnswer(inv ->
                replicaResults(inv.getArgument(1), p -> 1, 1).stream()
                        .takeWhile(r -> !"seaweedfs-filer".equals(r.getName())).toList());

        // 在功能依赖中途截断，后续功能应阻断，Operator 只提示，节点覆盖缺失不增加告警。
        List<ComponentStatusDTO> rows = managementWith(client).status("c1");
        assertThat(find(rows, "istio").getFeatureBlocks()).isEmpty();
        assertThat(find(rows, "seaweedfs").getFeatureBlocks().get("object-storage"))
                .contains("Filer", "暂时无法获取");
        assertThat(find(rows, "harbor").getFeatureBlocks().get("container-registry")).contains("Harbor Registry");
        assertThat(find(rows, "calico").getFeatureWarning()).contains("Tigera Operator状态未知");
        assertThat(find(rows, "longhorn").getFeatureWarnings()).isEmpty();
    }

    @Test
    void nullAndShortResponsesKeepUnobservedPrimaryWorkloadsUnknown() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenReturn(null)
                .thenReturn(List.of(probe("kube-system", true, 1, 1, "v1")));
        List<ComponentStatusDTO> empty = managementWith(client).status("c1");
        assertThat(find(empty, "metrics-server").getState()).isEqualTo(ClusterComponentService.UNKNOWN);
        assertThat(find(empty, "istio").getDetail()).contains("探测结果不完整");

        // 使用独立缓存，让第二次请求真正收到只含第一个主体的短列表。
        List<ComponentStatusDTO> shortBatch = managementWith(client).status("c1");
        assertThat(find(shortBatch, "metrics-server").getVersion()).isEqualTo("v1");
        assertThat(find(shortBatch, "prometheus-operator").getState()).isEqualTo(ClusterComponentService.UNKNOWN);
        assertThat(find(shortBatch, "calico").getState()).isEqualTo(ClusterComponentService.UNKNOWN);
    }

    @ParameterizedTest
    @CsvSource({"calico-system,kube-system", "kube-system,calico-system"})
    void partialMissCannotHideAnUnreadableLocationButARealHitStillWins(String failed, String other) {
        WorkloadProbeResultDTO error = probe(failed, false, null, null, null, "读取失败");
        ComponentStatusDTO unknown = find(svc(List.of(error)).status("c1"), "calico");
        assertThat(unknown.getState()).isEqualTo(ClusterComponentService.UNKNOWN);
        assertThat(unknown.getDetail()).contains("读取失败");
        assertThat(ClusterComponentService.reasonOf(unknown, "Calico", "network")).contains("重新探测");

        WorkloadProbeResultDTO hit = probe(other, true, 1, 1, "v3");
        ComponentStatusDTO installed = find(svc(List.of(error, hit)).status("c1"), "calico");
        assertThat(installed.getState()).isEqualTo(ClusterComponentService.HEALTHY);
        assertThat(installed.getNamespace()).isEqualTo(other);
        assertThat(find(svc(List.of()).status("c1"), "calico").getState())
                .isEqualTo(ClusterComponentService.NOT_INSTALLED);
    }

    @Test
    void shortResponseAfterAnExplicitMissLeavesTheOtherLocationUnknown() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenAnswer(inv -> {
            List<WorkloadProbeTargetDTO> targets = inv.getArgument(1);
            // 第一个安装位置明确未命中，备用位置及以后所有结果缺失。
            return targets.stream().takeWhile(target -> !("kube-system".equals(target.getNamespace())
                            && "calico-kube-controllers".equals(target.getName())))
                    .map(target -> probe(target.getNamespace(), false, null, null, null)).toList();
        });
        ComponentStatusDTO row = find(svcWith(client, DEFAULT_GROUPS).status("c1"), "calico");
        assertThat(row.getState()).isEqualTo(ClusterComponentService.UNKNOWN);
        assertThat(row.getDetail()).contains("探测结果不完整");
    }

    @Test
    void longhornManagerWarningPrecedesNodeCoverageWithoutBlockingStorage() {
        ClusterComponentService service = managementWithReplicas(p -> switch (Objects.toString(p.name(), "")) {
            case "longhorn-manager" -> 1;
            case "longhorn-csi-plugin" -> 0;
            default -> 2;
        }, 2);

        ComponentStatusDTO row = find(service.status("c1"), "longhorn");
        assertThat(row.getState()).isEqualTo(ClusterComponentService.HEALTHY);
        assertThat(row.getFeatureBlocks()).isEmpty();
        assertThat(row.getFeatureWarnings().get("longhorn-storage"))
                .containsSubsequence("Longhorn Manager", "1/2", "Longhorn CSI 节点插件", "0/2");
    }

    @Test
    void gpuControllerPartialReadinessKeepsActualCountsAndExternalOwnership() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        GpuOperatorPreflightDTO p = new GpuOperatorPreflightDTO();
        p.setOperatorOwnership("EXTERNAL");
        p.setReleaseOwnership("EXTERNAL");
        p.getControllers().add(new GpuOperatorPreflightDTO.Controller(
                "external-gpu", "controller", "nvcr.io/nvidia/gpu-operator:v26.7.3", "v26.7.3", false, 1, 2, "EXTERNAL"));
        when(client.gpuPreflight("c1")).thenReturn(p);
        ClusterComponentService service = svcWith(client, DEFAULT_GROUPS);
        ComponentStatusDTO gpu = find(service.adminStatus("c1"), "gpu-operator");
        assertThat(gpu.getState()).isEqualTo("INSTALLED_UNHEALTHY");
        assertThat(gpu.getFeatureWarning()).contains("GPU Operator 控制器", "1/2");
        assertThat(gpu.getGpuBlockReason()).isNotBlank();
        assertThat(service.flags("c1")).doesNotContainKey("gpu-operator-management");
    }

    @Test
    void gpuAdminStatusShowsExternalControllerInCustomNamespaceOnCpuOnlyCluster() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        GpuOperatorPreflightDTO p = new GpuOperatorPreflightDTO();
        p.setOperatorOwnership("EXTERNAL");
        p.setReleaseOwnership("ABSENT");
        p.setNfdOwnership("ABSENT");
        p.setPluginState("ABSENT");
        p.setDraAvailable(true);
        p.setDiscoveredGpuNodes(0);
        p.setReportedGpuNodes(0);
        p.getControllers().add(new GpuOperatorPreflightDTO.Controller(
                "external-gpu", "controller", "nvcr.io/nvidia/gpu-operator:v26.7.3", "v26.7.3", true, 1, 1, "EXTERNAL"));
        when(client.gpuPreflight("c1")).thenReturn(p);
        ClusterComponentService svc = svcWith(client, DEFAULT_GROUPS);
        ComponentStatusDTO gpu = find(svc.adminStatus("c1"), "gpu-operator");
        assertThat(gpu.getNamespace()).isEqualTo("external-gpu");
        assertThat(gpu.getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(gpu.getDetail()).contains("已发现 GPU 节点 0");
        assertThat(gpu.getGpuBlockReason()).contains("复用");
        assertThat(svc.flags("c1")).doesNotContainKey("gpu-operator-management");
    }

    @Test
    void aMissingComponentIsNotInstalledButStillSaysWhereWeLooked() {
        // Review Focus #4：候选位置之外**没去看**，所以措辞是"在平台已知的位置没找到"，
        // 而不是断言"这个集群没装"
        ClusterComponentService svc = svc(List.of(probe("kube-system", false, null, null, null)));

        ComponentStatusDTO s = find(svc.status("c1"), "metrics-server");

        assertThat(s.getState()).isEqualTo("NOT_INSTALLED");
        assertThat(s.getDetail()).contains("没有找到");
    }

    @Test
    void gpuOperatorAllowsImageSourceSelectionWhileCalicoRemainsOfficialOnly() {
        List<ComponentStatusDTO> rows = svc(List.of()).adminStatus("c1");

        assertThat(find(rows, "gpu-operator").isImageMirroring()).isTrue();
        assertThat(find(rows, "calico").isImageMirroring()).isFalse();
    }

    @Test
    void gpuEditFormRestoresOfficialSelectionFromInstallSnapshot() {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("gpu-operator");
        op.setStatus("SUCCESS");
        op.setValuesSnapshot("""
                {"platform-gpu-operator":{"driver":{"enabled":false}},
                 "__platform":{"imageSource":"OFFICIAL"}}
                """);
        PlatformComponentOperationMapper ops = operationMapper();
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(), capability(DEFAULT_GROUPS),
                client, cache(), profileService(), new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO gpu = find(svc.status("c1"), "gpu-operator");
        assertThat(gpu.isImageMirroring()).isTrue();
        assertThat(gpu.getImageSourceCurrent()).isEqualTo("OFFICIAL");
    }

    @Test
    void calicoHostEndpointIsLiveAndAdminOnlyEvenForAnUnhealthyController() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        WorkloadProbeResultDTO node = probe("calico-system", true, 1, 2, "v3.33.0");
        node.setKind("daemonset");
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of(node)));
        CalicoHostEndpointStatusDTO live = new CalicoHostEndpointStatusDTO(false, true, null, "31");
        when(client.calicoHostEndpoint("c1")).thenReturn(live).thenThrow(new IllegalStateException("unreachable"));
        ClusterComponentService service = svcWith(client, DEFAULT_GROUPS);

        assertThat(find(service.adminStatus("c1"), "calico").getCalicoHostEndpoint()).isEqualTo(live);
        assertThat(find(service.status("c1"), "calico").getCalicoHostEndpoint()).isNull();
        CalicoHostEndpointStatusDTO unavailable = find(service.adminStatus("c1"), "calico").getCalicoHostEndpoint();
        assertThat(unavailable.enabled()).isNull();
        assertThat(unavailable.editable()).isFalse();
        assertThat(unavailable.reason()).contains("无法读取");
        verify(client, times(2)).calicoHostEndpoint("c1");
    }

    @Test
    void diagnosticsOnlyEnrichAdminRowsAndDoNotChangeFlagsOrCachedState() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        WorkloadProbeResultDTO node = probe("calico-system", true, 3, 4, "v3.30.3");
        node.setKind("daemonset");
        node.setName("calico-node");
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of(node, probe("monitor", true, 1, 1, "1"))));
        ComponentHealth.Issue diagnosis = new ComponentHealth.Issue("OFFLINE", "节点 gpu-node1 离线，1 个副本未就绪");
        when(client.diagnoseComponents(eq("c1"), any()))
                .thenAnswer(inv -> inv.<List<ComponentHealth.Target>>getArgument(1).stream().map(t ->
                        new ComponentHealth(t.code(), List.of(), "calico-node".equals(t.name())
                                ? List.of(new ComponentHealth.Workload(t.name(), t.namespace(), t.kind(), 3, 4,
                                List.of(diagnosis))) : List.of())).toList())
                .thenThrow(new IllegalStateException("timeout"));
        ClusterComponentService service = svcWith(client, DEFAULT_GROUPS);
        assertThat(service.flags("c1").get("network").available()).isTrue();
        assertThat(service.flags("c1").get("network").warning()).contains("3/4");
        ComponentStatusDTO calico = find(service.adminStatus("c1"), "calico");
        assertThat(calico.getState()).isEqualTo("INSTALLED_UNHEALTHY");
        assertThat(calico.getHealthIssues()).containsExactly(diagnosis);
        assertThat(calico.getNodeCoverage().getFirst().issues()).containsExactly(diagnosis);
        assertThat(find(service.status("c1"), "calico").getNodeCoverage()).isNull();
        assertThat(find(service.status("c1"), "calico").getHealthIssues()).isNull();
        ComponentStatusDTO unavailable = find(service.adminStatus("c1"), "calico");
        assertThat(unavailable.getHealthIssues().getFirst().category()).isEqualTo("UNKNOWN");
        assertThat(unavailable.getReady()).isEqualTo(3);
        verify(client, times(2)).diagnoseComponents(anyString(), any());
    }

    @Test
    void ipamRequiresBothApiVersionsWithoutBlockingCalicoNetwork() {
        WorkloadProbeResultDTO controller = probe("calico-system", true, 1, 1, null);
        WorkloadProbeResultDTO nodes = probe("calico-system", true, 3, 4, null);
        nodes.setKind("daemonset");
        List<WorkloadProbeResultDTO> workloads = List.of(controller, nodes);
        ClusterComponentService v3Only = svcWithGroups(workloads, Map.of("projectcalico.org", List.of("v3")));
        Map<String, ComponentFlagDTO> flags = v3Only.flags("c1");
        ComponentFlagDTO ipam = flags.get("ipam");
        assertThat(ipam.available()).isFalse();
        assertThat(ipam.reason()).contains("crd.projectcalico.org/v1", "刷新集群能力");
        assertThat(ipam.warning()).isNull();
        assertThat(flags.get("network").available()).isTrue();
        assertThat(flags.get("network").warning()).contains("3/4");
        ComponentStatusDTO calico = find(v3Only.status("c1"), "calico");
        assertThat(calico.getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(calico.getFeatureBlocks()).containsOnlyKeys("ipam").containsEntry("ipam", ipam.reason());
        Map<String, ComponentFlagDTO> legacy =
                svcWithGroups(workloads, Map.of("crd.projectcalico.org", List.of("v1"))).flags("c1");
        assertThat(legacy.get("ipam").reason()).contains("projectcalico.org/v3");
        assertThat(legacy.get("network").available()).isTrue();
        Map<String, ComponentFlagDTO> wrongVersion = svcWithGroups(workloads, Map.of("projectcalico.org", List.of("v3"),
                "crd.projectcalico.org", List.of("v1beta1"))).flags("c1");
        assertThat(wrongVersion.get("ipam")).isEqualTo(ipam);
        assertThat(svc(workloads).flags("c1").get("ipam")).isEqualTo(flags.get("network"));
    }

    @Test
    void missingIpamApiDoesNotHideMissingUnhealthyOrUnknownCalico() {
        Map<String, List<String>> groups = Map.of("projectcalico.org", List.of("v3"));
        ClusterComponentService absent = svcWithGroups(List.of(), groups);
        ClusterComponentService unhealthy = svcWithGroups(List.of(probe("calico-system", true, 0, 1, null)), groups);
        ClusterComponentService unknown = svcThrowingWithGroups(new IllegalStateException("timeout"), groups);
        assertThat(absent.flags("c1").get("ipam").reason()).contains("未安装", "Calico");
        assertThat(unhealthy.flags("c1").get("ipam").reason()).contains("运行异常");
        assertThat(unknown.flags("c1").get("ipam").reason()).contains("重新探测");
        for (ClusterComponentService service : List.of(absent, unhealthy, unknown)) {
            assertThat(find(service.status("c1"), "calico").getFeatureBlocks()).isEmpty();
        }
    }

    @Test
    void calicoDegradationIsVisibleWithoutDisablingTheControllerOrDisclosingClusterDetails() {
        WorkloadProbeResultDTO controller = probe("calico-system", true, 1, 1, "v3.30.3");
        controller.setName("calico-kube-controllers");
        WorkloadProbeResultDTO nodes = probe("calico-system", true, 3, 4, "v3.30.3");
        nodes.setKind("daemonset");
        nodes.setDetail("节点 gpu-node1 离线");
        WorkloadProbeResultDTO operator = probe("tigera-operator", true, 0, 1, "v1.2.3");
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of(controller, nodes, operator)));
        ClusterComponentService service = svcWith(client, DEFAULT_GROUPS);
        Map<String, ComponentFlagDTO> flags = service.flags("c1");
        ComponentFlagDTO network = flags.get("network");
        assertThat(network.available()).isTrue();
        assertThat(network.missing()).isEmpty();
        assertThat(network.reason()).isNull();
        assertThat(network.warning()).contains("节点代理", "3/4", "Tigera Operator", "0/1", "仍可操作")
                .doesNotContain("calico-system", "tigera-operator", "gpu-node1", "v3.30.3", "v1.2.3");
        assertThat(flags.get("ipam")).isEqualTo(network);
        assertThat(flags.get("ci").warning()).isNull();
        assertThat(find(service.status("c1"), "calico").getFeatureWarning()).isEqualTo(network.warning());
        ArgumentCaptor<List<WorkloadProbeTargetDTO>> targets = ArgumentCaptor.forClass(List.class);
        verify(client, Mockito.atLeastOnce()).probe(eq("c1"), targets.capture());
        assertThat(targets.getValue()).filteredOn(p -> !"crd".equals(p.getKind()))
                .allSatisfy(p -> assertThat(ProbeNamespaces.DEFAULT).contains(p.getNamespace()));
        assertThat(targets.getValue()).filteredOn(p -> "seaweedfs-master".equals(p.getName()))
                .singleElement().satisfies(p -> assertThat(p.getImageRepo()).isNull());
        verify(client, Mockito.never()).diagnoseComponents(anyString(), any());
    }

    @Test
    void calicoDegradationIsScopedToTheInstallationAndNeverOverridesAHardBlock() {
        WorkloadProbeResultDTO controller = probe("calico-system", true, 1, 1, null);
        WorkloadProbeResultDTO nodes = probe("calico-system", true, 4, 4, null);
        nodes.setKind("daemonset");
        WorkloadProbeResultDTO operator = probe("tigera-operator", true, 0, 1, null);
        ComponentFlagDTO healthy = svc(List.of(controller, nodes)).flags("c1").get("network");
        assertThat(healthy.available()).isTrue();
        assertThat(healthy.warning()).isNull();
        ComponentFlagDTO degraded = svc(List.of(controller, nodes, operator)).flags("c1").get("ipam");
        assertThat(degraded.warning()).contains("Tigera Operator").doesNotContain("节点代理");
        WorkloadProbeResultDTO error = probe("tigera-operator", false, null, null, null, "internal-token-123");
        ComponentFlagDTO unknown = svc(List.of(controller, nodes, error)).flags("c1").get("network");
        assertThat(unknown.available()).isTrue();
        assertThat(unknown.warning()).contains("状态未知").doesNotContain("internal-token-123");
        WorkloadProbeResultDTO legacy = probe("kube-system", true, 2, 2, null);
        legacy.setKind("daemonset");
        assertThat(svc(List.of(legacy, operator)).flags("c1").get("network").warning()).isNull();
        controller.setReady(0);
        ComponentFlagDTO blocked = svc(List.of(controller, nodes, operator)).flags("c1").get("network");
        assertThat(blocked.available()).isFalse();
        assertThat(blocked.reason()).contains("Calico", "运行异常");
        assertThat(blocked.warning()).isNull();
    }

    @Test
    void seaweedRequiresTheMasterEvenWhenAllOtherServicesAreReady() {
        WorkloadProbeResultDTO master = probe("platform-storage", true, 0, 1, "4.17");
        master.setKind("statefulset");
        master.setName("seaweedfs-master");
        ClusterComponentService unhealthy = svc(List.of(master));
        assertThat(unhealthy.seaweedUnavailableReason("c1")).contains("SeaweedFS", "运行异常");
        assertThat(svc(List.of()).seaweedUnavailableReason("c1")).contains("未安装", "SeaweedFS");
        master.setReady(1);
        ClusterComponentService healthy = svc(List.of(master));
        assertThat(healthy.seaweedInstalled("c1")).isTrue();
        assertThat(find(healthy.status("c1"), "seaweedfs").getWorkloadName()).isEqualTo("seaweedfs-master");
        List<WorkloadProbeResultDTO> results = aligned(List.of(master));
        results.stream().filter(r -> "seaweedfs-s3".equals(r.getName())).forEach(r -> r.setFound(false));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(results);
        assertThat(svcWith(client, DEFAULT_GROUPS).seaweedUnavailableReason("c1")).contains("S3");
    }

    @Test
    void controllerHealthIsIndependentOfNodeCoverageAndLastOperation() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        WorkloadProbeResultDTO calico = probe("calico-system", true, 1, 1, "v3.33.0");
        calico.setName("calico-kube-controllers");
        WorkloadProbeResultDTO node = probe("calico-system", true, 3, 4, "v3.33.0");
        node.setKind("daemonset");
        node.setName("calico-node");
        WorkloadProbeResultDTO istio = probe("istio-system", true, 1, 1, "1.31.3");
        istio.setName("istiod");
        WorkloadProbeResultDTO prom = probe("monitor", true, 1, 1, "0.94.1");
        prom.setName("platform-kps-kube-promethe-operator");
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of(calico, node, istio, prom)));
        ComponentHealth.Issue issue = new ComponentHealth.Issue("OFFLINE", "节点 gpu-node1 离线");
        when(client.diagnoseComponents(eq("c1"), any())).thenAnswer(inv ->
                inv.<List<ComponentHealth.Target>>getArgument(1).stream().map(t -> {
                    boolean ds = "daemonset".equals(t.kind());
                    boolean offline = ds && !"istio-cni-node".equals(t.name());
                    return new ComponentHealth(t.code(), List.of(), List.of(new ComponentHealth.Workload(
                            t.name(), t.namespace(), t.kind(), offline ? 3 : ds ? 4 : 1, ds ? 4 : 1,
                            offline ? List.of(issue) : List.of())));
                }).toList());
        ClusterComponentService service = svcWith(client, DEFAULT_GROUPS);
        List<ComponentStatusDTO> rows = service.adminStatus("c1");
        ComponentStatusDTO network = find(rows, "calico");
        assertThat(network.getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(network.getCoreServices()).allMatch(w -> w.ready() == 1 && w.issues().isEmpty());
        assertThat(network.getNodeCoverage()).allMatch(w -> w.ready() == 3 && w.issues().contains(issue));
        assertThat(service.flags("c1").get("network").available()).isTrue();
        assertThat(find(rows, "istio").getNodeCoverage()).extracting(ComponentHealth.Workload::ready).containsExactly(4, 3);
        ComponentStatusDTO monitoring = find(rows, "prometheus-operator");
        assertThat(monitoring.getCoreServices()).extracting(ComponentHealth.Workload::name)
                .contains("prometheus-platform-kps-kube-promethe-prometheus", "alertmanager-platform-kps-kube-promethe-alertmanager")
                .doesNotContain("platform-thanos-query");
        assertThat(monitoring.getNodeCoverage()).singleElement().satisfies(w -> assertThat(w.issues()).containsExactly(issue));
        assertThat(find(service.status("c1"), "prometheus-operator").getCoreServices()).isNull();
        verify(client).diagnoseComponents(eq("c1"), any());
    }

    @Test
    void unavailableCoverageDoesNotOverwriteInstallationOrHealthyWorkloads() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        WorkloadProbeResultDTO istio = probe("istio-system", true, 1, 1, "1.31.3");
        istio.setName("istiod");
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of(istio)));
        when(client.diagnoseComponents(eq("c1"), any())).thenAnswer(inv ->
                inv.<List<ComponentHealth.Target>>getArgument(1).stream().map(t ->
                        "daemonset".equals(t.kind())
                                ? new ComponentHealth(t.code(), List.of(new ComponentHealth.Issue("UNKNOWN", "无法探测")))
                                : new ComponentHealth(t.code(), List.of(), List.of(new ComponentHealth.Workload(
                                        t.name(), t.namespace(), t.kind(), 1, 1, List.of())))).toList());
        ComponentStatusDTO row = find(svcWith(client, DEFAULT_GROUPS).adminStatus("c1"), "istio");
        assertThat(row.getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(row.getNodeCoverage()).hasSize(2).allMatch(w -> w.ready() == null && w.issues().size() == 1);
        assertThat(row.getCoreServices()).allMatch(w -> w.ready() == 1 && w.issues().isEmpty());
    }

    @Test
    void gpuControllerChecksUseItsOwnNamespaceAndExplainMissingController() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        GpuOperatorPreflightDTO p = new GpuOperatorPreflightDTO();
        p.setReleaseOwnership("PLATFORM");
        GpuOperatorPreflightDTO.Controller c = new GpuOperatorPreflightDTO.Controller(
                "gpu-operator", "controller", "nvcr.io/nvidia/gpu-operator:v26.7.3", "v26.7.3", false, null, 1, "PLATFORM");
        p.getControllers().add(c);
        when(client.gpuPreflight("c1")).thenReturn(p);
        ClusterComponentService svc = svcWith(client, DEFAULT_GROUPS);
        ComponentHealth.Issue issue = new ComponentHealth.Issue("OFFLINE","节点离线");
        when(client.diagnoseComponents(eq("c1"),any())).thenAnswer(inv -> inv.<List<ComponentHealth.Target>>getArgument(1)
                .stream().map(t -> new ComponentHealth(t.code(), List.of(), "controller".equals(t.name())
                        ? List.of(new ComponentHealth.Workload(t.name(), t.namespace(), t.kind(), 0, 1, List.of(issue)))
                        : List.of())).toList());
        assertThat(find(svc.adminStatus("c1"), "gpu-operator").getHealthIssues()).containsExactly(issue);
        p.getControllers().clear();
        assertThat(find(svc.adminStatus("c1"), "gpu-operator").getHealthIssues().getFirst().message()).contains("未找到");
    }

    @Test
    void noControllerReadWhenCalicoIsAbsent() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        List<ComponentStatusDTO> rows = svcWith(client, DEFAULT_GROUPS).adminStatus("c1");
        assertThat(find(rows, "calico").getCalicoHostEndpoint()).isNull();
        verify(client, Mockito.never()).calicoHostEndpoint(anyString());
    }

    @Test
    void calicoInstalledTheLegacyWayInKubeSystemIsStillDetected() {
        // 老 calico.yaml / 早期 tigera-operator 的 DaemonSet 在 kube-system。认不出来 =
        // 页面显示「未安装」→ 用户点安装 → 撞已有 CRD/对象的 ownership 冲突（2026-10-22）
        WorkloadProbeResultDTO legacy = probe("kube-system", true, 3, 3, "v3.28.0");
        legacy.setKind("daemonset");
        ClusterComponentService svc = svc(List.of(legacy));

        ComponentStatusDTO s = find(svc.status("c1"), "calico");

        assertThat(s.getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(s.getNamespace()).isEqualTo("kube-system");
    }

    @Test
    void zeroDesiredReplicasIsNotHealthy() {
        // Review Focus #2：被 scale 到 0 的 Deployment，0/0 判成"健康"是错的 —— 它根本没在跑
        ClusterComponentService svc = svc(List.of(probe("kube-system", true, 0, 0, "v0.7.2")));

        assertThat(find(svc.status("c1"), "metrics-server").getState()).isEqualTo("INSTALLED_UNHEALTHY");
    }

    @Test
    void readyBelowDesiredIsUnhealthyAndTheDetailSaysByHowMuch() {
        ClusterComponentService svc = svc(List.of(probe("istio-system", true, 1, 2, "1.30.3")));

        ComponentStatusDTO s = find(svc.status("c1"), "istio");

        assertThat(s.getState()).isEqualTo("INSTALLED_UNHEALTHY");
        assertThat(s.getDetail()).contains("1/2");
    }

    @Test
    void aProbeFailureIsUnknownNotMissing() {
        // ⭐ Review Focus #1：集群断开时页面必须说"探测不到"，而不是"没装"
        ClusterComponentService svc = svc(List.of(probe("kube-system", false, null, null, null, "连接被拒")));

        assertThat(find(svc.status("c1"), "metrics-server").getState()).isEqualTo("UNKNOWN");
    }

    @Test
    void aWholeProbeThatThrowsLeavesEveryProbedComponentUnknown() {
        // spec §11：集群断开时页面照常打开。**只要有判据失败**就 UNKNOWN（保守，不猜）
        ClusterComponentService svc = svcThrowingWithGroups(new RuntimeException("k8s-server 不可达"),
                Map.of("gateway.networking.k8s.io", List.of("v1")));

        List<ComponentStatusDTO> all = svc.status("c1");

        assertThat(find(all, "metrics-server").getState()).isEqualTo("UNKNOWN");
        assertThat(find(all, "istio").getState()).isEqualTo("UNKNOWN");
    }

    @Test
    void aCrdOnlyComponentIsHealthyWhenTheCrdIsFoundAndCarriesItsVersion() {
        // CRD 判据的通用覆盖（生产目录当前没有纯 CRD 组件，用测试目录钉住这条能力）
        ClusterComponentService svc = svcWithCatalog(crdOnlyCatalog(),
                List.of(probeCrd("gateways.gateway.networking.k8s.io", "v1.6.2")),
                Map.of("gateway.networking.k8s.io", List.of("v1")));

        ComponentStatusDTO s = find(svc.status("c1"), "crd-demo");

        assertThat(s.getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(s.getVersion()).isEqualTo("v1.6.2");
        assertThat(s.getReady()).isNull();
        assertThat(s.getDesired()).isNull();
    }

    @ParameterizedTest
    @CsvSource({"true,true", "true,false", "false,true", "false,false"})
    void lateProbeCannotReplaceANewerResultAcrossInstances(boolean firstRefresh, boolean secondRefresh)
            throws Exception {
        Map<String, String> store = new ConcurrentHashMap<>();
        ClusterService clusters = profileService();
        K8sComponentClient client = mock(K8sComponentClient.class);
        ClusterComponentService first = sharedService(client, store, clusters);
        ClusterComponentService second = sharedService(client, store, clusters);
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger calls = new AtomicInteger();
        when(client.probe(eq("c1"), any())).thenAnswer(inv -> {
            boolean slow = calls.incrementAndGet() == 1;
            if (slow) {
                started.countDown();
                assertThat(release.await(10, TimeUnit.SECONDS)).isTrue();
            }
            return aligned(List.of(probe("kube-system", true, 1, 1, slow ? "old" : "new")));
        });
        // 两个实例只共享缓存。让先发请求在后发请求已完成持久化和发布之后才返回。
        try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> older = workers.submit(() -> requestProbe(first, firstRefresh));
            try {
                assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
                requestProbe(second, secondRefresh);
            } finally {
                release.countDown();
            }
            older.get(10, TimeUnit.SECONDS);
        }
        assertThat(find(first.status("c1"), "metrics-server").getVersion()).isEqualTo("new");
        verify(client, times(2)).probe(eq("c1"), any());
        verify(clusters, times((firstRefresh ? 1 : 0) + (secondRefresh ? 1 : 0)))
                .saveProbedVersions(eq("c1"), Mockito.anyLong(), Mockito.anyLong(), any());
    }

    @Test
    void connectionChangeMakesThePreviousCacheEntryUnreachable() {
        ClusterService clusters = profileService();
        when(clusters.probeState("c1")).thenReturn(new ClusterService.ProbeState(7, 0));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any()))
                .thenReturn(aligned(List.of(probe("kube-system", true, 1, 1, "old"))))
                .thenReturn(aligned(List.of(probe("kube-system", true, 1, 1, "new"))));
        ClusterComponentService service = sharedService(client, new HashMap<>(), clusters);
        assertThat(find(service.status("c1"), "metrics-server").getVersion()).isEqualTo("old");
        when(clusters.probeState("c1")).thenReturn(new ClusterService.ProbeState(8, 0));
        assertThat(find(service.status("c1"), "metrics-server").getVersion()).isEqualTo("new");
        verify(client, times(2)).probe(eq("c1"), any());
    }

    @Test
    void newerDatabaseObservationBlocksBothReadingAndPublishingStaleSnapshots() {
        ClusterService clusters = profileService();
        Map<String, String> store = new HashMap<>();
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any()))
                .thenReturn(aligned(List.of(probe("kube-system", true, 1, 1, "old"))))
                .thenReturn(aligned(List.of(probe("kube-system", true, 1, 1, "new"))));
        ClusterComponentService service = sharedService(client, store, clusters);
        service.status("c1");
        // 另一个实例保存了版本但 Redis 写入失败，旧缓存尚未过期。
        long next = System.currentTimeMillis() + 60000;
        when(clusters.probeState("c1")).thenReturn(new ClusterService.ProbeState(1, next))
                .thenReturn(new ClusterService.ProbeState(1, next + 10));
        assertThat(find(service.status("c1"), "metrics-server").getVersion()).isEqualTo("new");
        service.status("c1");
        service.status("c1");
        verify(client, times(3)).probe(eq("c1"), any());
    }

    @Test
    void failedReservationStillProbesAndSavesVersionsButNeverBlindlyOverwrites() {
        ClusterService clusters = profileService();
        RedisJsonCache cache = mock(RedisJsonCache.class);
        when(cache.beginSample(anyString(), Mockito.anyLong(), any())).thenReturn(-1L);
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenReturn(aligned(List.of()));
        ClusterComponentService service = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache, clusters, new ComponentRecipeCatalog(),
                operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);
        service.refresh("c1");
        verify(clusters).saveProbedVersions(eq("c1"), eq(1L), Mockito.longThat(time -> time > 0), any());
        verify(cache, Mockito.never()).publishSample(anyString(), Mockito.anyLong(), any(), any());
    }

    private static void requestProbe(ClusterComponentService service, boolean refresh) {
        if (refresh) {
            service.refresh("c1");
        } else {
            service.status("c1");
        }
    }

    private static ClusterComponentService sharedService(K8sComponentClient client, Map<String, String> store,
                                                         ClusterService clusters) {
        return new ClusterComponentService(new ClusterComponentCatalog(), capability(DEFAULT_GROUPS), client,
                cacheOver(store), clusters, new ComponentRecipeCatalog(), operationMapper(),
                ClusterComponentServiceTest::unconfiguredRegistry);
    }

    @Test
    void theCacheExpiringCausesAFreshProbe() {
        // spec §8：TTL 过期后重探（store 清空 = 过期）
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        Map<String, String> store = new HashMap<>();
        ClusterComponentService svc = new ClusterComponentService(
                new ClusterComponentCatalog(), capability(DEFAULT_GROUPS), client, cacheOver(store),
                profileService(), new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        svc.status("c1");
        store.clear(); // 45s 到期
        svc.status("c1");

        verify(client, times(2)).probe(eq("c1"), any());
    }

    @Test
    void theCrdVersionLabelFromTheCatalogReachesTheAdapter() {
        // CRD 判据指定读 gateway.networking.k8s.io/bundle-version —— 这个配置必须传到
        // k8s-core，否则只能靠"任意 *bundle-version"兜底（显式配置形同虚设）
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(List.of());
        ClusterComponentService svc = new ClusterComponentService(
                crdOnlyCatalog(), capability(DEFAULT_GROUPS), client, cache(),
                profileService(), new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        svc.status("c1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<WorkloadProbeTargetDTO>> captor = ArgumentCaptor.forClass(List.class);
        verify(client).probe(eq("c1"), captor.capture());
        WorkloadProbeTargetDTO crd = captor.getValue().stream()
                .filter(t -> "crd".equals(t.getKind())).findFirst().orElseThrow();
        assertThat(crd.getVersionLabel()).isEqualTo("gateway.networking.k8s.io/bundle-version");
        assertThat(crd.getName()).isEqualTo("gateways.gateway.networking.k8s.io");
    }

    @Test
    void theDetailFromTheAdapterIsCarriedIntoTheStatus() {
        // Review Focus #5：多命中时"命中 2 个（a, b），取 a"必须原样到前端 ——
        // 否则健康组件（升级残留/新旧两版并存通常都是健康的）的详情永远不会被看到。
        ClusterComponentService svc = svc(List.of(probeWithDetail("istio-system", "命中 2 个（istiod-a, istiod-b），取 istiod-a")));

        assertThat(find(svc.status("c1"), "istio").getDetail())
                .isEqualTo("命中 2 个（istiod-a, istiod-b），取 istiod-a");
    }

    @Test
    void aStaleApiGroupDoesNotMakeACrdOnlyComponentLookInstalled() {
        // 真实事故（2026-10-18 手动验证）：Helm 卸载不删 CRD，capability 快照也不会自己刷新 ——
        // group 还在**不能**当"已装"。有活判据时它是唯一权威，版本列空着才是诚实的。
        ClusterComponentService svc = svcWithCatalog(crdOnlyCatalog(),
                List.of(probeCrdMissing("gateways.gateway.networking.k8s.io")),
                Map.of("gateway.networking.k8s.io", List.of("v1")));

        ComponentStatusDTO s = find(svc.status("c1"), "crd-demo");

        assertThat(s.getState()).isEqualTo("NOT_INSTALLED");
        assertThat(s.getVersion()).isNull();
        assertThat(s.getDetail()).contains("没有找到 CRD");
    }

    @Test
    void anUninstalledWorkloadIsNotInstalledEvenWhenTheApiGroupRemains() {
        // 2026-10-18 手动验证：`helm uninstall` 旧 Prometheus 后 monitor 下已无 Deployment，
        // 但 monitoring.coreos.com 的 CRD（10 个）与 capability 快照都还在 ——
        // 以前会显示「已安装且健康」，让用户以为卸载没生效。
        ClusterComponentService svc = svcWithGroups(
                List.of(probe("monitor", false, null, null, null)),
                Map.of("monitoring.coreos.com", List.of("v1")));

        ComponentStatusDTO s = find(svc.status("c1"), "prometheus-operator");

        assertThat(s.getState()).isEqualTo("NOT_INSTALLED");
        // 详情要点出"group 还在是因为 CRD 残留"，否则排障时看不出为什么它以前显示已安装
        assertThat(s.getDetail()).contains("monitoring.coreos.com").contains("CRD");
    }

    @Test
    void anUndetectedClusterIsUnknownEverywhere() {
        // capability 列为空 = 未探测（既有口径）→ 所有组件都 UNKNOWN，不是 NOT_INSTALLED
        ClusterComponentService svc = svcWithGroups(List.of(), Map.of());

        assertThat(svc.status("c1")).allSatisfy(s -> assertThat(s.getState()).isEqualTo("UNKNOWN"));
    }

    /** 没有能力快照时，即使工作负载已就绪也不填运行信息，业务集群的配方仍可展示。 */
    @Test
    void missingCapabilitiesKeepRecipeFieldsButSuppressLiveWorkloadData() {
        WorkloadProbeResultDTO ready = probe("monitor", true, 1, 1, "v1");
        ClusterComponentService service = svcWithGroups(List.of(ready), Map.of());

        ComponentStatusDTO row = find(service.status("c1"), "prometheus-operator");

        assertThat(row.getState()).isEqualTo("UNKNOWN");
        assertThat(row.getDetail()).isEqualTo("尚未探测集群 API 能力");
        assertThat(row.getNamespace()).isNull();
        assertThat(row.getVersion()).isNull();
        assertThat(row.getSupportedActions()).containsExactly(ComponentAction.INSTALL, ComponentAction.UPGRADE,
                ComponentAction.EDIT, ComponentAction.UNINSTALL);
        assertThat(row.getAvailableVersions()).isNotEmpty();
        assertThat(row.getReleases()).isNotEmpty();
        assertThat(row.getEditableFields()).isNotEmpty();
        assertThat(row.isPlatformAlerting()).isTrue();
    }

    /** 工作负载已命中但副本数缺项时，保留探测到的版本和实际计数，健康状态仍为未知。 */
    @ParameterizedTest
    @CsvSource({",2", "1,"})
    void incompleteReplicaCountsKeepObservedWorkloadData(Integer ready, Integer desired) {
        WorkloadProbeResultDTO workload = probe("kube-system", true, ready, desired, "v0.7.2");
        ClusterComponentService service = svc(List.of(workload));

        ComponentStatusDTO row = find(service.status("c1"), "metrics-server");

        assertThat(row.getState()).isEqualTo("UNKNOWN");
        assertThat(row.getDetail()).isEqualTo("工作负载副本数不完整，请重新探测");
        assertThat(row.getNamespace()).isEqualTo("kube-system");
        assertThat(row.getVersion()).isEqualTo("v0.7.2");
        assertThat(row.getReady()).isEqualTo(ready);
        assertThat(row.getDesired()).isEqualTo(desired);
        assertThat(row.getAvailableVersions()).isNotEmpty();
    }

    @Test
    void flagsCarryNoVersionOrNamespace() {
        // 租户侧投影有意砍掉版本与命名空间 —— 租户不需要知道 istiod 装在哪儿
        ClusterComponentService svc = svc(List.of(probe("tekton-pipelines", true, 1, 1, "v1.15.3")));

        Map<String, ?> flags = svc.flags("c1");

        assertThat(flags).containsKey("ci");
        assertThat(flags.get("ci").toString()).doesNotContain("tekton-pipelines").doesNotContain("v1.15.3");
    }

    @Test
    void partialPrimaryWorkloadsKeepEveryCatalogFeatureAvailableAndExposeRealAdminCounts() {
        List<ComponentDef> components = new ClusterComponentCatalog().all().stream()
                .filter(def -> !def.probes().isEmpty()).toList();
        List<ComponentProbe> primaries = components.stream().map(def -> def.probes().getFirst()).toList();
        ClusterComponentService service = managementWithReplicas(p -> primaries.contains(p) ? 1 : 2, 2);
        Map<String, ComponentFlagDTO> flags = service.flags("c1");
        List<ComponentStatusDTO> admin = service.adminStatus("c1");
        Map<String, ComponentFlagDTO> offline =
                managementWithReplicas(p -> primaries.contains(p) ? 0 : 2, 2).flags("c1");

        for (ComponentDef def : components) {
            ComponentStatusDTO row = find(admin, def.code());
            assertThat(row.getState()).as(def.code()).isEqualTo("INSTALLED_UNHEALTHY");
            assertThat(row.getReady()).isEqualTo(1);
            assertThat(row.getDesired()).isEqualTo(2);
            assertThat(row.getDetail()).contains("1/2");
            for (String feature : def.features()) {
                ComponentFlagDTO usable = flags.get(feature);
                assertThat(usable.available()).as(feature).isTrue();
                assertThat(usable.reason()).isNull();
                assertThat(usable.missing()).isEmpty();
                String label = "csi-driver-nfs".equals(def.code()) ? "NFS CSI 卷供应控制器" : def.name();
                assertThat(usable.warning()).contains(label, "1/2").doesNotContain("internal-version");
                ComponentFlagDTO blocked = offline.get(feature);
                assertThat(blocked.available()).as(feature).isFalse();
                assertThat(blocked.missing()).contains(def.name());
                assertThat(blocked.reason()).contains(def.name(), "运行异常");
                assertThat(blocked.warning()).isNull();
            }
        }
        assertThat(flags.get("otel-logs")).isEqualTo(flags.get("otel-collection"));
        assertThat(flags).doesNotContainKey("gpu-operator-management");
    }

    @Test
    void multipleDegradedDependenciesKeepTheirCountsAndExplainTheImpactOnce() {
        Map<String, ComponentFlagDTO> flags =
                managementWithReplicas(p -> "ztunnel".equals(p.name()) ? 2 : 3, 4).flags("c1");
        assertThat(flags.get("ambient-mesh").warning()).contains("ztunnel 部分就绪（2/4）", "CNI 部分就绪（3/4）")
                .containsOnlyOnce("未就绪节点上的功能可能受限");
        assertThat(flags.get("object-storage").warning()).contains("Volume", "Filer", "S3")
                .containsOnlyOnce("仍可使用").doesNotContain("。；");
    }

    @Test
    void partialNodeCoverageWarnsOnlyTheAffectedFeature() {
        Map.of("ztunnel", "ambient-mesh",
                "istio-cni-node", "ambient-mesh",
                "platform-kps-prometheus-node-exporter", "metrics-charts",
                "csi-nfs-node", "volume-snapshot",
                "longhorn-csi-plugin", "longhorn-storage",
                "longhorn-manager", "longhorn-storage").forEach((name, affected) -> {
            ClusterComponentService service = managementWithReplicas(p -> name.equals(p.name()) ? 3 : 4, 4);
            Map<String, ComponentFlagDTO> flags = service.flags("c1");
            assertThat(flags.get(affected).warning()).as(name).contains("3/4", "节点");
            flags.forEach((feature, flag) -> {
                assertThat(flag.available()).as("%s → %s", name, feature).isTrue();
                assertThat(flag.reason()).isNull();
                if (!affected.equals(feature)) {
                    assertThat(flag.warning()).as(feature).isNull();
                }
            });
            ComponentDef component = new ClusterComponentCatalog().componentsOf(affected).getFirst();
            ComponentStatusDTO row = find(service.status("c1"), component.code());
            assertThat(row.getState()).isEqualTo("INSTALLED_HEALTHY");
            assertThat(row.getFeatureWarning()).isNull();
            assertThat(row.getFeatureWarnings()).containsOnlyKeys(affected);
        });
    }

    @Test
    void ambientNeedsBothNodeServicesEvenWhenTheControlPlaneCanStillServe() {
        for (String missing : List.of("ztunnel", "istio-cni-node")) {
            ClusterComponentService service = managementWithReplicas(p -> missing.equals(p.name()) ? 0
                    : "istio-system".equals(p.namespace()) ? 3 : 4, 4);
            Map<String, ComponentFlagDTO> flags = service.flags("c1");
            ComponentFlagDTO ambient = flags.get("ambient-mesh");
            assertThat(ambient.available()).as(missing).isFalse();
            assertThat(ambient.reason()).contains("未就绪");
            assertThat(ambient.warning()).isNull();
            for (String feature : List.of("service-mesh", "routes")) {
                assertThat(flags.get(feature).available()).isTrue();
                assertThat(flags.get(feature).warning()).contains("Istio", "3/4").doesNotContain("ztunnel", "CNI");
            }
        }
    }

    @Test
    void featureServicesAllowPartialReplicasButRequireAtLeastOneReadyInstance() {
        List<ClusterComponentService.FeatureProbe> dependencies = ClusterComponentService.FEATURE_PROBES;
        List<ComponentProbe> targets = dependencies.stream().map(ClusterComponentService.FeatureProbe::target).toList();
        ClusterComponentService partial = managementWithReplicas(p -> targets.contains(p) ? 1 : 2, 2);
        ClusterComponentService offline = managementWithReplicas(p -> targets.contains(p) ? 0 : 2, 2);
        Map<String, ComponentFlagDTO> partialFlags = partial.flags("c1");
        Map<String, ComponentFlagDTO> offlineFlags = offline.flags("c1");
        for (ClusterComponentService.FeatureProbe dependency : dependencies) {
            String feature = dependency.feature();
            if (ClusterComponentService.HARBOR_ROUTE.equals(feature)) {
                assertThat(find(partial.status("c1"), "istio").getFeatureWarnings().get(feature))
                        .contains(dependency.label(), "1/2");
                assertThat(find(offline.status("c1"), "istio").getFeatureBlocks().get(feature))
                        .contains(dependency.label(), "未就绪");
                continue;
            }
            assertThat(partialFlags.get(feature).available()).as(feature).isTrue();
            assertThat(partialFlags.get(feature).warning()).contains(dependency.label(), "1/2");
            assertThat(offlineFlags.get(feature).available()).as(feature).isFalse();
            assertThat(offlineFlags.get(feature).reason()).contains("未就绪");
            assertThat(offlineFlags.get(feature).warning()).isNull();
        }
        assertThat(partialFlags.get("otel-logs")).isEqualTo(partialFlags.get("otel-collection"));
        assertThat(offlineFlags.get("routes").available()).isTrue();
    }

    @Test
    void meshAndRoutesRequireAnInstalledIstio() {
        // service-mesh 现在只依赖 istio（Gateway API 已并入同一安装单元，2026-10-19）
        ClusterComponentService svc = svc(List.of(probe("istio-system", true, 1, 1, "1.30.3")));

        Map<String, ComponentFlagDTO> flags = svc.flags("c1");
        assertThat(flags.get("service-mesh").available()).isTrue();
        assertThat(flags.get("routes").available()).isTrue();

        // istio 没找到 → 整块不可用，并点名缺谁
        Map<String, ComponentFlagDTO> missingFlags = svc(List.of()).flags("c1");
        assertThat(missingFlags.get("service-mesh").available()).isFalse();
        assertThat(missingFlags.get("service-mesh").missing()).contains("Istio");
    }

    /** 复用状态缓存模拟卸载、重装。即使 API 组发现暂时滞后，也要按最新工作负载刷新资源指标能力。 */
    @Test
    void metricsRemovalAndReinstallRefreshHpaCapabilityOnTheSameCluster() {
        K8sComponentClient client = mock(K8sComponentClient.class);
        List<WorkloadProbeResultDTO> installed = aligned(List.of(probe("kube-system", true, 1, 1, "v0.9.0")));
        when(client.probe(eq("c1"), any())).thenReturn(installed).thenReturn(aligned(List.of())).thenReturn(installed);
        ClusterComponentService service = svcWith(client, Map.of("metrics.k8s.io", List.of("v1beta1")));
        assertThat(service.flags("c1").get("hpa-resource-metrics").available()).isTrue();

        service.refresh("c1");
        assertThat(find(service.status("c1"), "metrics-server").getState()).isEqualTo("NOT_INSTALLED");
        assertThat(service.flags("c1").get("hpa-resource-metrics").available()).isFalse();

        service.refresh("c1");
        assertThat(find(service.status("c1"), "metrics-server").getState()).isEqualTo("INSTALLED_HEALTHY");
        assertThat(service.flags("c1").get("hpa-resource-metrics").available()).isTrue();
        verify(client, times(3)).probe(eq("c1"), any());
    }

    @Test
    void gateReasonsDistinguishMissingUnhealthyAndIncompleteProbes() {
        String feature = "hpa-resource-metrics";
        assertThat(svc(List.of()).flags("c1").get(feature).reason()).contains("未安装", "metrics-server");
        assertThat(svc(List.of(probe("kube-system", true, 0, 1, "v1"))).flags("c1").get(feature).reason())
                .contains("运行异常", "检查");
        assertThat(svc(List.of(probe("kube-system", true, null, null, "v1"))).flags("c1").get(feature).reason())
                .contains("重新探测");
        assertThat(svcThrowing(new IllegalStateException("timeout")).flags("c1").get(feature).reason())
                .contains("重新探测").doesNotContain("未安装");
    }

    @Test
    void anOperatorAloneDoesNotProvideAmbientOrAnOtelCollector() {
        List<WorkloadProbeResultDTO> results = aligned(List.of(probe("istio-system", true, 1, 1, "v1"),
                probe("opentelemetry-operator-system", true, 1, 1, "v1")));
        results.stream().filter(r -> "ztunnel".equals(r.getName())
                || "platform-otel-gateway-collector".equals(r.getName())).forEach(r -> r.setFound(false));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(results);
        Map<String, ComponentFlagDTO> flags = svcWith(client, DEFAULT_GROUPS).flags("c1");
        assertThat(flags.get("service-mesh").available()).isTrue();
        assertThat(flags.get("ambient-mesh").reason()).contains("ztunnel");
        assertThat(flags.get("otel-collection").reason()).contains("Collector");
        assertThat(flags.get("otel-logs").available()).isFalse();
    }

    @Test
    void theOtelLogsFlagRequiresLogsEnabledInTheLastSuccessfulInstall() {
        // 只装 operator 不开「应用日志」→ gateway 没有 logs 管道；工作负载页要据此禁掉日志开关
        PlatformComponentOperationMapper ops = operationMapper();
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(
                List.of(probe("opentelemetry-operator-system", true, 1, 1, "0.161.0"))));
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService(),
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setValuesSnapshot("{\"__platform\":{\"otel\":{\"logsEnabled\":false}}}");
        when(ops.selectLatestSuccess("c1", "otel-operator")).thenReturn(op);
        assertThat(svc.flags("c1").get("otel-logs").available()).isFalse();
        assertThat(svc.flags("c1").get("otel-logs").reason()).contains("应用日志");

        op.setValuesSnapshot("{\"__platform\":{\"otel\":{\"logsEnabled\":true}}}");
        assertThat(svc.flags("c1").get("otel-logs").available()).isTrue();
        // 旧快照仍含日志配置时，卸载成功后功能也要立即关闭。
        op.setAction("UNINSTALL");
        assertThat(svc.flags("c1").get("otel-logs").available()).isFalse();
    }

    @Test
    void ciDoesNotDependOnTheTektonOperator() {
        // ⭐ operator 是安装来源，不是 CI 的功能前提：官方 release 清单装的 Tekton 没有 operator，照样能跑
        ClusterComponentService svc = svc(List.of(probe("tekton-pipelines", true, 1, 1, "v1.15.3")));

        assertThat(svc.flags("c1").get("ci").available()).isTrue();
        assertThat(new ClusterComponentCatalog().componentsOf("ci"))
                .extracting(d -> d.code()).containsExactly("tekton");
    }

    @Test
    void aComponentWithARecipeCarriesTheAvailableChartVersions() {
        // 前端据此决定「安装/升级」是否给按钮、以及升级时列出哪些版本
        ClusterComponentService svc = svc(List.of(probe("kube-system", false, null, null, null)));

        assertThat(find(svc.status("c1"), "metrics-server").getAvailableVersions()).containsExactly("3.14.0");
    }

    @Test
    void editableFieldsCarryKeyLabelTypeAndDefault() {
        // 前端据此渲染表单；契约值（🔒）不在其中
        ClusterComponentService svc = svc(List.of(probe("kube-system", false, null, null, null)));

        List<EditableFieldDTO> fields = find(svc.status("c1"), "metrics-server").getEditableFields();

        assertThat(fields).hasSize(1);
        assertThat(fields.get(0).getKey()).isEqualTo("replicas");
        assertThat(fields.get(0).getType()).isEqualTo("number");
        assertThat(fields.get(0).getDefaultValue()).isEqualTo(1);
        assertThat(fields.get(0).getLabel()).isEqualTo("副本数");
    }

    @Test
    void prometheusExposesStorageAsStorageClassAndSizeFields() {
        // 存储不做 JSON 文本域：SC 走集群下拉（storageClass），容量按带单位的输入框（size）。
        // 顺序即表单顺序（recipe 用 LinkedHashMap 固定）
        ClusterComponentService svc = svc(List.of());

        List<EditableFieldDTO> fields = find(svc.status("c1"), "prometheus-operator").getEditableFields();

        assertThat(fields).extracting(EditableFieldDTO::getKey)
                .containsExactly(
                        "prometheus.prometheusSpec.retention",
                        "prometheus.prometheusSpec.replicas",
                        "prometheus.prometheusSpec.storageSpec.volumeClaimTemplate.spec.storageClassName",
                        "prometheus.prometheusSpec.storageSpec.volumeClaimTemplate.spec.resources.requests.storage",
                        "prometheus.prometheusSpec.nodeSelector",
                        "alertmanager.alertmanagerSpec.storage.volumeClaimTemplate.spec.storageClassName",
                        "alertmanager.alertmanagerSpec.storage.volumeClaimTemplate.spec.resources.requests.storage",
                        "alertmanager.alertmanagerSpec.nodeSelector",
                        "grafana.enabled");
        assertThat(fields).filteredOn(f -> f.getType().equals("node"))
                .extracting(EditableFieldDTO::getGroup)
                .containsExactly("Prometheus", "Alertmanager");
        assertThat(fields).filteredOn(f -> f.getKey().endsWith(".storageClassName"))
                .hasSize(2).allSatisfy(f -> assertThat(f.getType()).isEqualTo("storageClass"));
        assertThat(fields).filteredOn(f -> f.getKey().endsWith(".requests.storage"))
                .hasSize(2).allSatisfy(f -> assertThat(f.getType()).isEqualTo("size"));
        assertThat(fields).filteredOn(f -> f.getKey().endsWith(".requests.storage"))
                .extracting(EditableFieldDTO::getDefaultValue)
                .containsExactly("50Gi", "10Gi");
    }

    @Test
    void istioResourcesRenderAsAFourFieldFormNotJson() {
        // 资源限制不再用 JSON 文本域：前端按 type=resources 渲染 requests/limits × cpu/memory
        // 四格输入，默认值仍带结构（表单用它预填）
        ClusterComponentService svc = svc(List.of());

        EditableFieldDTO resources = find(svc.status("c1"), "istio").getEditableFields().stream()
                .filter(f -> f.getKey().equals("resources"))
                .findFirst().orElseThrow();

        assertThat(resources.getType()).isEqualTo("resources");
        assertThat(resources.getLabel()).isEqualTo("资源限制");
        assertThat(resources.getDefaultValue()).isEqualTo(Map.of(
                "requests", Map.of("cpu", "100m", "memory", "256Mi"),
                "limits", Map.of("cpu", "1", "memory", "1Gi")));
    }

    @Test
    void istioDeclaresEveryChartAndItsApplicationVersion() {
        // Istio 是 6 个 release 的安装单元：组件版本只认主 release istiod（1.31.3），
        // Gateway API（1.6.2）是随附依赖。之前"取第一个 release"会把组件版本报成 1.6.2。
        ClusterComponentService svc = svc(List.of());

        ComponentStatusDTO istio = find(svc.status("c1"), "istio");

        assertThat(istio.getAvailableVersions()).containsExactly("1.31.3");
        assertThat(istio.getReleases())
                .extracting(ComponentReleaseDTO::getReleaseName)
                .containsExactly("platform-gateway-api", "istio-base", "istiod",
                        "istio-cni", "ztunnel", "external-gateway");
        assertThat(istio.getReleases())
                .filteredOn(ComponentReleaseDTO::isPrimary)
                .singleElement()
                .satisfies(r -> {
                    assertThat(r.getReleaseName()).isEqualTo("istiod");
                    assertThat(r.getChartVersion()).isEqualTo("1.31.3");
                    assertThat(r.getAppVersion()).isEqualTo("1.31.3");
                });
        assertThat(istio.getReleases())
                .filteredOn(r -> r.getReleaseName().equals("platform-gateway-api"))
                .singleElement()
                .satisfies(r -> {
                    assertThat(r.getChartVersion()).isEqualTo("1.6.2");
                    assertThat(r.isPrimary()).isFalse();
                });
    }

    @Test
    void theInstalledChartVersionComesFromTheLastSuccessNotTheRecipe() {
        // 集群组件页「版本 → chart」显示的是**已装**版本（最近一次成功操作记的 toVersion），
        // 不是 recipe 里"现在能装"的版本。recipe 升到 1.31.3 之后，一个还停在 1.30.6 的集群
        // 若显示成 1.31.3，用户会以为已经升过了（2026-10-26 用户指出这条读错了）。
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("istio");
        op.setStatus("SUCCESS");
        op.setToVersion("1.30.6");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));

        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService business = mock(ClusterService.class);
        when(business.requireProfile("c1")).thenReturn("BUSINESS");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), business,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO istio = find(svc.status("c1"), "istio");

        assertThat(istio.getInstalledChartVersion()).isEqualTo("1.30.6");
        assertThat(istio.getAvailableVersions()).containsExactly("1.31.3");
    }

    @Test
    void istioStatusOnlyRestoresHostnameAndSecretName() {
        PlatformComponentOperation installed = new PlatformComponentOperation();
        installed.setComponentCode("istio");
        installed.setStatus("SUCCESS");
        installed.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"app.example.org","secretName":"app-tls",
                  "tlsCert":"must-not-return","tlsKey":"must-not-return"}}}
                """);
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(installed));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService service = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService("BUSINESS"),
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO result = find(service.status("c1"), "istio");

        assertThat(result.getIstioHttpsCurrent()).isEqualTo(
                new AppGatewayHttps.Settings("app.example.org", "app-tls"));
        assertThat(result.toString()).doesNotContain("must-not-return");
    }

    /** 失败的证书配置不能显示成正在使用，已安装的普通组件仍应回填用户选择的镜像来源。 */
    @Test
    void failedHttpsIsNotCurrentAndMirroredChartsRestoreTheirSource() {
        PlatformComponentOperation draft = new PlatformComponentOperation();
        draft.setComponentCode("istio");
        draft.setStatus("FAILED");
        draft.setValuesSnapshot("""
                {"__platform":{"istioHttps":{"hostname":"draft.example.org","secretName":"not-installed"}}}
                """);
        PlatformComponentOperation installed = new PlatformComponentOperation();
        installed.setComponentCode("metrics-server");
        installed.setStatus("SUCCESS");
        installed.setValuesSnapshot("""
                {"__platform":{"imageSource":"OFFICIAL"}}
                """);
        PlatformComponentOperationMapper ops = operationMapper();
        when(ops.selectLatestAttempts("c1")).thenReturn(List.of(draft));
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(installed));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService service = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService("BUSINESS"),
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        List<ComponentStatusDTO> rows = service.status("c1");
        assertThat(find(rows, "istio").getIstioHttpsCurrent()).isNull();
        assertThat(find(rows, "metrics-server").getImageSourceCurrent()).isEqualTo("OFFICIAL");
    }

    @Test
    void aFailedAttemptStillPrefillsTheEditFormButNotTheInstalledVersion() {
        // 装失败（Harbor 装完但同步挂了就是这种）时，操作记录里**有**提交过的参数：
        // 编辑表单要按它预填，否则地址/端口全变默认值，用户得凭记忆重填（2026-10-27 用户撞到）。
        // 但「已装版本」不能拿失败记录顶 —— 那会把失败显示成装好了。
        PlatformComponentOperation failed = new PlatformComponentOperation();
        failed.setComponentCode("harbor");
        failed.setStatus("FAILED");
        failed.setToVersion("1.19.4");
        failed.setValuesSnapshot("{\"__platform\":{\"harbor\":{\"exposeMode\":\"nodePort\","
                + "\"host\":\"10.0.0.5\",\"nodePort\":30002,\"port\":80,"
                + "\"https\":true,\"httpsPort\":443,\"httpsNodePort\":30443,"
                + "\"httpProxy\":\"http://192.168.31.239:7890\","
                + "\"noProxy\":\"127.0.0.1,localhost\","
                + "\"databaseMode\":\"internal\",\"redisMode\":\"internal\"}}}");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of());
        when(ops.selectLatestAttempts("c1")).thenReturn(List.of(failed));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService("MANAGEMENT"),
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO harbor = find(svc.status("c1"), "harbor");

        assertThat(harbor.getHarborCurrent()).isNotNull();
        assertThat(harbor.getHarborCurrent().getHost()).isEqualTo("10.0.0.5");
        // HTTPS 与代理必须回显：漏了的话表单看着像没填，重放还可能把它们丢掉
        assertThat(harbor.getHarborCurrent().getHttps()).isTrue();
        assertThat(harbor.getHarborCurrent().getHttpsPort()).isEqualTo(443);
        assertThat(harbor.getHarborCurrent().getHttpsNodePort()).isEqualTo(30443);
        assertThat(harbor.getHarborCurrent().getHttpProxy()).isEqualTo("http://192.168.31.239:7890");
        assertThat(harbor.getHarborCurrent().getNoProxy()).isEqualTo("127.0.0.1,localhost");
        assertThat(harbor.getInstalledChartVersion()).isNull();
    }

    @Test
    void aRecordedVersionThatBelongsToAnotherChartIsReportedAsUnknown() {
        // 存量脏数据：2026-10-20 之前 Istio 的 toVersion 记的是第一个 release（Gateway API 的 1.6.2）。
        // 这种值与组件无关，不能冒充成「已装 chart 版本」——返回 null（页面显示「—」），
        // 等下次重放写入正确的值。
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("istio");
        op.setStatus("SUCCESS");
        op.setToVersion("1.6.2");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));

        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService business = mock(ClusterService.class);
        when(business.requireProfile("c1")).thenReturn("BUSINESS");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), business,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        assertThat(find(svc.status("c1"), "istio").getInstalledChartVersion()).isNull();
    }

    @Test
    void externalGatewayServiceTypeAndPortsGetDedicatedWidgets() {
        // Service 类型走下拉（不是自由文本）；端口列表走表格编辑器（不是 JSON 文本域）
        ClusterComponentService svc = svc(List.of());

        List<EditableFieldDTO> fields = find(svc.status("c1"), "istio").getEditableFields();

        EditableFieldDTO type =
                fields.stream().filter(f -> f.getKey().equals("service.type")).findFirst().orElseThrow();
        assertThat(type.getLabel()).isEqualTo("Service 类型");
        assertThat(type.getType()).isEqualTo("select");
        assertThat(type.getOptions()).containsExactly("LoadBalancer", "NodePort", "ClusterIP");
        assertThat(type.getDefaultValue()).isEqualTo("LoadBalancer");

        EditableFieldDTO ports =
                fields.stream().filter(f -> f.getKey().equals("service.ports")).findFirst().orElseThrow();
        assertThat(ports.getLabel()).isEqualTo("端口列表");
        assertThat(ports.getType()).isEqualTo("ports");
        // 分组：istiod 的控制面字段与入口字段分开渲染
        assertThat(fields).filteredOn(f -> f.getKey().equals("service.type"))
                .extracting(EditableFieldDTO::getGroup)
                .containsExactly("对外入口（external-gateway）");
        assertThat(fields).filteredOn(f -> f.getKey().equals("replicaCount"))
                .extracting(EditableFieldDTO::getGroup)
                .containsExactly("控制面（istiod）");
    }

    @Test
    void monitoringEchoesHostnamesAndThanosStorageFromBothReleases() {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("prometheus-operator");
        op.setStatus("SUCCESS");
        op.setValuesSnapshot("""
                {"platform-kps":{"prometheus":{"prometheusSpec":{"nodeSelector":{"kubernetes.io/hostname":"master"}}}},
                 "platform-thanos":{"receive":{"nodeSelector":{"kubernetes.io/hostname":"node1"},
                   "persistence":{"storageClass":"local-client","size":"15Gi"}}}}
                """);
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("MANAGEMENT");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);
        List<EditableFieldDTO> fields = find(svc.status("c1"), "prometheus-operator").getEditableFields();
        assertThat(fields).filteredOn(f -> f.getType().equals("node")).hasSize(5);
        assertThat(fields).filteredOn(f -> f.getKey().equals("prometheus.prometheusSpec.nodeSelector"))
                .singleElement().satisfies(f -> assertThat(f.getCurrentValue()).isEqualTo("master"));
        assertThat(fields).filteredOn(f -> "Thanos Receive".equals(f.getGroup()))
                .extracting(EditableFieldDTO::getCurrentValue)
                .containsExactly("local-client", "15Gi", "node1");
    }

    @Test
    void multiReleaseComponentsEchoEditableValuesFromTheOwningRelease() {
        // Istio 的可编辑字段分散在 istiod（副本/资源）与 external-gateway（Service 类型/端口）两个 release；
        // 旧实现只读「第一个 release」（Gateway API）的快照，编辑表单全部回退默认值（2026-10-20 用户实报「没有回显」）
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("istio");
        op.setStatus("SUCCESS");
        op.setValuesSnapshot("{"
                + "\"platform-gateway-api\":{},"
                + "\"istiod\":{\"replicaCount\":2,\"autoscaleEnabled\":false,"
                + "\"resources\":{\"requests\":{\"cpu\":\"200m\",\"memory\":\"512Mi\"},"
                + "\"limits\":{\"cpu\":\"2\",\"memory\":\"2Gi\"}}},"
                + "\"external-gateway\":{\"service\":{\"type\":\"NodePort\",\"ports\":["
                + "{\"name\":\"http2\",\"port\":80,\"targetPort\":8080,\"protocol\":\"TCP\"},"
                + "{\"name\":\"admin\",\"port\":8443,\"targetPort\":8443,\"protocol\":\"TCP\","
                + "\"nodePort\":30080}]}}}");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));

        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("BUSINESS");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        List<EditableFieldDTO> fields = find(svc.status("c1"), "istio").getEditableFields();

        // istiod 的字段
        assertThat(fields).filteredOn(f -> f.getKey().equals("replicaCount"))
                .extracting(EditableFieldDTO::getCurrentValue)
                .containsExactly(2);
        assertThat(fields).filteredOn(f -> f.getKey().equals("resources"))
                .extracting(f -> String.valueOf(f.getCurrentValue()))
                .anySatisfy(v -> assertThat(v).contains("200m").contains("2Gi"));
        // external-gateway 的字段
        assertThat(fields).filteredOn(f -> f.getKey().equals("service.type"))
                .extracting(EditableFieldDTO::getCurrentValue)
                .containsExactly("NodePort");
        assertThat(fields).filteredOn(f -> f.getKey().equals("service.ports"))
                .extracting(f -> String.valueOf(f.getCurrentValue()))
                .anySatisfy(v -> assertThat(v).contains("admin").contains("30080"));
    }

    @Test
    void editableFieldsCarryGroupsAndTheDurationWidget() {
        // 表单按 group 分节渲染；Thanos 保留期是时长输入（不是自由文本）
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("MANAGEMENT");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO prom = find(svc.status("c1"), "prometheus-operator");

        EditableFieldDTO retention = prom.getEditableFields().stream()
                .filter(f -> f.getKey().equals("compactor.retention.resolutionRaw"))
                .findFirst().orElseThrow();
        assertThat(retention.getType()).isEqualTo("duration");
        assertThat(retention.getGroup()).isEqualTo("Thanos 对象存储（管理集群）");
        assertThat(retention.getLabel()).isEqualTo("原始数据保留期");

        assertThat(prom.getEditableFields())
                .filteredOn(f -> f.getKey().equals("prometheus.prometheusSpec.retention"))
                .extracting(EditableFieldDTO::getGroup)
                .containsExactly("指标保留");
        assertThat(prom.getEditableFields())
                .filteredOn(f -> f.getKey().equals("grafana.enabled"))
                .extracting(EditableFieldDTO::getGroup)
                .containsExactly("基础配置");
    }

    @Test
    void availableVersionsOnlyCarryTheComponentsOwnChart() {
        // 管理集群的 Prometheus recipe 里含随附的 platform-thanos 0.47.2。
        // 版本列表只能报组件本体（platform-kps 92.10.1）—— 混进 thanos 的版本会让 UI 出现
        // 「已装 92.10.1，可升级到 0.47.2」这种荒唐提示（2026-10-18 实锤）
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("MANAGEMENT");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        assertThat(find(svc.status("c1"), "prometheus-operator").getAvailableVersions())
                .containsExactly("92.10.1");
        // Thanos Receive 地址进表单（管理集群预填集群内 receive，端口是 chart 的 remote-write 10908）
        ComponentStatusDTO prom = find(svc.status("c1"), "prometheus-operator");
        assertThat(prom.isThanosRemoteWrite()).isTrue();
        assertThat(prom.getDefaultThanosReceiveUrl())
                .isEqualTo("http://platform-thanos-receive.monitor.svc:10908/api/v1/receive");
    }

    @Test
    void installedComponentsCarryTheEffectivePlatformUrls() {
        // 编辑表单要预填**当前生效**的地址（上次成功操作的 __platform 快照），不是平台默认值 ——
        // 否则用户改完再打开编辑，看到的还是默认值，分不清哪个在生效
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("prometheus-operator");
        op.setStatus("SUCCESS");
        op.setValuesSnapshot("{\"platform-kps\":{\"prometheus\":{\"prometheusSpec\":"
                + "{\"retention\":\"30d\"}}},"
                + "\"__platform\":{"
                + "\"alertWebhookUrl\":\"http://now:8081/alert/webhook\","
                + "\"thanosReceiveUrl\":\"http://now-receive:10908/api/v1/receive\","
                + "\"thanosInstall\":{\"namespace\":\"monitor\",\"secretName\":\"minio-creds\","
                + "\"endpoint\":\"minio.default.svc:9000\",\"bucket\":\"thanos\",\"insecureSkipVerify\":true}}}");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        PlatformComponentOperation tektonOp = new PlatformComponentOperation();
        tektonOp.setComponentCode("tekton");
        tektonOp.setStatus("SUCCESS");
        tektonOp.setValuesSnapshot("{\"__platform\":{\"tektonProfile\":\"basic\"}}");
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op, tektonOp));

        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("MANAGEMENT");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO prom = find(svc.status("c1"), "prometheus-operator");

        assertThat(prom.getAlertWebhookUrl()).isEqualTo("http://now:8081/alert/webhook");
        assertThat(prom.getThanosReceiveUrl()).isEqualTo("http://now-receive:10908/api/v1/receive");
        // 可编辑字段也要带当前生效值：改完 retention 再打开编辑，不能还显示 recipe 默认的 15d
        assertThat(prom.getEditableFields())
                .filteredOn(f -> f.getKey().endsWith("prometheusSpec.retention"))
                .extracting(EditableFieldDTO::getCurrentValue)
                .containsExactly("30d");
        // Thanos 安装参数同样要能回填（Secret / MinIO / 跳过 HTTPS 校验都允许装完后改）
        assertThat(prom.getThanosInstallCurrent().getSecretName()).isEqualTo("minio-creds");
        assertThat(prom.getThanosInstallCurrent().getEndpoint()).isEqualTo("minio.default.svc:9000");
        assertThat(prom.getThanosInstallCurrent().getBucket()).isEqualTo("thanos");
        assertThat(prom.getThanosInstallCurrent().isInsecureSkipVerify()).isTrue();
        // Tekton profile：表单可选的默认值与当前生效值
        ComponentStatusDTO tekton = find(svc.status("c1"), "tekton");
        assertThat(tekton.isTektonProfile()).isTrue();
        assertThat(tekton.getDefaultTektonProfile()).isEqualTo("all");
        assertThat(tekton.getTektonProfileCurrent()).isEqualTo("basic");
    }

    /** 检查遥测组件行中配置开关与当前观测值的对应关系。 */
    @ParameterizedTest
    @CsvSource({"true, true", "false, false", ", true"})
    void theOtelRowCarriesItsFlagsAndCurrentValues(Boolean skipVerify, boolean expected) {
        // 编辑页和安装回放都应保留显式选择，缺少开关的旧快照沿用原有自签配置。
        String tlsOption = skipVerify == null ? "" : ",\"insecureSkipVerify\":" + skipVerify;
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("otel-operator");
        op.setStatus("SUCCESS");
        op.setValuesSnapshot("{\"__platform\":{\"otel\":{"
                + "\"tempoEndpoint\":\"tempo.example:4317\","
                + "\"samplingPercentage\":25,\"gatewayReplicas\":2,\"logsEnabled\":true,"
                // 重试时使用已补齐的绑定，表单不需要提交内部桶 ID。
                + "\"tempoStorage\":{\"endpoint\":\"seaweedfs-s3.platform-storage:8333\","
                + "\"source\":\"PLATFORM\",\"bucketName\":\"tempo\",\"tenantId\":\"tenant-a\",\"bucketId\":\"obk_tempo\","
                + "\"credentialSecret\":{\"namespace\":\"monitor\",\"name\":\"platform-tempo-objstore\"},"
                + "\"insecureSkipVerify\":true,\"plaintext\":true},"
                + "\"gatewayCpuLimit\":\"2\",\"gatewayMemoryLimit\":\"3Gi\","
                + "\"es\":{\"endpoint\":\"https://es:9200\","
                + "\"credentialSecret\":{\"namespace\":\"monitor\",\"name\":\"es-es-elastic-user\"}"
                + tlsOption + "}}}}");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));

        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("MANAGEMENT");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO otel = find(svc.status("c1"), "otel-operator");

        assertThat(otel.isOtelInstrumentation()).isTrue();
        assertThat(otel.isTempoInstall()).isTrue();
        assertThat(otel.isTempoRemoteWrite()).isTrue();
        assertThat(otel.getDefaultTempoEndpoint()).isEqualTo("platform-tempo.monitor.svc:4317");
        assertThat(otel.getTempoEndpoint()).isEqualTo("tempo.example:4317");
        assertThat(otel.getOtelInstallCurrent().getSamplingPercentage()).isEqualTo(25);
        assertThat(otel.getOtelInstallCurrent().getEs().isInsecureSkipVerify()).isEqualTo(expected);
        assertThat(otel.getOtelInstallCurrent().getEs().getCredentialSecret().getName())
                .isEqualTo("es-es-elastic-user");
        // 只回填平台来源、租户和逻辑桶名，内部桶 ID 由提交时的历史快照决定。
        assertThat(otel.getOtelInstallCurrent().getTempoStorage().getSource())
                .isEqualTo(TempoStorageConfig.SOURCE_PLATFORM);
        assertThat(otel.getOtelInstallCurrent().getTempoStorage().getBucketName()).isEqualTo("tempo");
        assertThat(otel.getOtelInstallCurrent().getTempoStorage().getTenantId()).isEqualTo("tenant-a");
        // collector 网关的资源也要能回填（表单四个输入框）
        assertThat(otel.getOtelInstallCurrent().getGatewayCpuLimit()).isEqualTo("2");
        assertThat(otel.getOtelInstallCurrent().getGatewayMemoryLimit()).isEqualTo("3Gi");

        // Tempo 的资源限制也进表单（MANAGEMENT 才有 Tempo）：默认值来自 recipe
        EditableFieldDTO tempoResources = otel.getEditableFields().stream()
                .filter(f -> "tempo.resources".equals(f.getKey())).findFirst().orElseThrow();
        assertThat(tempoResources.getType()).isEqualTo("resources");
        assertThat(tempoResources.getGroup()).isEqualTo("资源限制");
        assertThat(tempoResources.getDefaultValue().toString()).contains("memory=2Gi");
    }

    @Test
    void theSeaweedfsRowExposesItsResourceFieldsForEditing() {
        // SeaweedFS 四个工作负载的资源限制（表单「资源限制」组）；当前值取上次成功的 values 快照
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("seaweedfs");
        op.setStatus("SUCCESS");
        op.setValuesSnapshot("{\"platform-seaweedfs\":{\"s3\":{\"resources\":{"
                + "\"requests\":{\"cpu\":\"100m\",\"memory\":\"256Mi\"},"
                + "\"limits\":{\"cpu\":\"2\",\"memory\":\"3Gi\"}}}}}");
        PlatformComponentOperationMapper ops = mock(PlatformComponentOperationMapper.class);
        when(ops.selectLatestSuccesses("c1")).thenReturn(List.of(op));

        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterService management = mock(ClusterService.class);
        when(management.requireProfile("c1")).thenReturn("MANAGEMENT");
        ClusterComponentService svc = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), management,
                new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);

        ComponentStatusDTO seaweed = find(svc.status("c1"), "seaweedfs");
        EditableFieldDTO s3 = seaweed.getEditableFields().stream()
                .filter(f -> "s3.resources".equals(f.getKey())).findFirst().orElseThrow();
        assertThat(s3.getType()).isEqualTo("resources");
        assertThat(s3.getGroup()).isEqualTo("资源限制");
        assertThat(s3.getLabel()).isEqualTo("S3 网关");
        assertThat(s3.getCurrentValue().toString()).contains("memory=3Gi");
        assertThat(seaweed.getEditableFields()).extracting(EditableFieldDTO::getKey)
                .contains("filer.resources", "volume.resources", "master.resources");
    }

    @Test
    void onlyPrometheusExposesPlatformAlerting() {
        // 表单据此显示"告警回调地址"输入框
        ClusterComponentService svc = svc(List.of());

        assertThat(find(svc.status("c1"), "prometheus-operator").isPlatformAlerting()).isTrue();
        assertThat(find(svc.status("c1"), "istio").isPlatformAlerting()).isFalse();
    }

    /** 两种画像共 23 份配方。首次探测和缓存命中都应返回相同的操作编码，不能受当前健康状态影响。 */
    @ParameterizedTest
    @CsvSource({"MANAGEMENT,12", "BUSINESS,11"})
    void statusExposesRecipeActionsForEachProfile(String profile, int count) {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService service = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService(profile), new ComponentRecipeCatalog(),
                operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);
        JsonMapper json = JsonMapper.builder().build();

        List<ComponentStatusDTO> statuses = service.status("c1");
        assertThat(statuses).hasSize(count);
        assertThat(statuses).extracting(ComponentStatusDTO::getCode).doesNotHaveDuplicates();
        for (ComponentStatusDTO row : statuses) {
            List<String> expected = switch (row.getCode()) {
                case "longhorn" -> List.of("INSTALL", "UPGRADE", "UNINSTALL");
                case "metrics-server", "cert-manager", "tekton", "csi-driver-nfs" ->
                        List.of("INSTALL", "UPGRADE", "EDIT", "UNINSTALL");
                case "otel-operator", "prometheus-operator" -> "BUSINESS".equals(profile)
                        ? List.of("INSTALL", "UPGRADE", "EDIT", "UNINSTALL") : List.of("INSTALL", "UPGRADE", "EDIT");
                case "gpu-operator" -> List.of("INSTALL", "UPGRADE", "REUSE");
                default -> List.of("INSTALL", "UPGRADE", "EDIT");
            };
            assertThat(json.valueToTree(row).path("supportedActions")).as("%s / %s", profile, row.getCode())
                    .isEqualTo(json.valueToTree(expected));
        }
        // 组件页从共享状态复制管理视图，实时探测额外字段时也要保留配方能力。
        List<ComponentStatusDTO> admin = service.adminStatus("c1");
        assertThat(json.valueToTree(admin).findValues("supportedActions"))
                .isEqualTo(json.valueToTree(statuses).findValues("supportedActions"));
        verify(client, times(1)).probe(eq("c1"), any());
    }

    @Test
    void whenTheProfileCannotBeReadTheVersionListIsEmpty() {
        // 画像读不到 → 取不到 recipe → 版本列表为空（探测本身照常，不因此整体失败）
        ClusterService failing = mock(ClusterService.class);
        when(failing.requireProfile("c1")).thenThrow(new RuntimeException("db down"));
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService svc = new ClusterComponentService(
                new ClusterComponentCatalog(), capability(DEFAULT_GROUPS), client, cache(),
                failing, new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);

        List<ComponentStatusDTO> rows = svc.status("c1");
        ComponentStatusDTO metrics = find(rows, "metrics-server");
        assertThat(metrics.getState()).isEqualTo("NOT_INSTALLED");
        assertThat(metrics.getAvailableVersions()).isEmpty();
        assertThat(metrics.getReleases()).isEmpty();
        assertThat(metrics.getEditableFields()).isEmpty();
        JsonMapper json = JsonMapper.builder().build();
        assertThat(rows).isNotEmpty().allSatisfy(row ->
                assertThat(json.valueToTree(row).path("supportedActions")).isEqualTo(json.createArrayNode()));
    }

    @Test
    void theSecondCallWithinTtlDoesNotProbeAgain() {
        // 门控收口后每个租户进 CI 页/网格页都会触发 —— 不挡就是几百次集群调用
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService svc = svcWith(client, DEFAULT_GROUPS);

        svc.status("c1");
        svc.status("c1");

        verify(client, times(1)).probe(eq("c1"), any());
    }

    // ==================== 夹具 ====================

    private static ClusterComponentService svc(List<WorkloadProbeResultDTO> overrides) {
        return svcWithGroups(overrides, DEFAULT_GROUPS);
    }

    private static ClusterComponentService svcWithGroups(List<WorkloadProbeResultDTO> overrides,
                                                         Map<String, List<String>> groups) {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(overrides));
        return svcWith(client, groups);
    }

    private static ClusterComponentService svcThrowing(RuntimeException e) {
        return svcThrowingWithGroups(e, DEFAULT_GROUPS);
    }

    private static ClusterComponentService svcThrowingWithGroups(RuntimeException e, Map<String, List<String>> groups) {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenThrow(e);
        return svcWith(client, groups);
    }

    /** 按请求目标生成探测结果，避免同命名空间同类型的工作负载互相覆盖。管理画像包含 Harbor。 */
    private static ClusterComponentService managementWithReplicas(ToIntFunction<ComponentProbe> ready, int desired) {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(eq("c1"), any())).thenAnswer(inv -> replicaResults(inv.getArgument(1), ready, desired));
        return managementWith(client);
    }

    private static List<WorkloadProbeResultDTO> replicaResults(List<WorkloadProbeTargetDTO> targets,
                                                              ToIntFunction<ComponentProbe> ready, int desired) {
        return targets.stream().map(target -> {
            ComponentProbe p =
                    new ComponentProbe(target.getNamespace(), target.getKind(), target.getImageRepo(), target.getName());
            WorkloadProbeResultDTO result =
                    probe(p.namespace(), true, ready.applyAsInt(p), desired, "internal-version");
            result.setKind(p.kind());
            result.setName(p.name() == null ? "controller" : p.name());
            return result;
        }).toList();
    }

    private static ClusterComponentService managementWith(K8sComponentClient client) {
        PlatformComponentOperationMapper ops = operationMapper();
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setValuesSnapshot("{\"__platform\":{\"otel\":{\"logsEnabled\":true}}}");
        when(ops.selectLatestSuccess("c1", "otel-operator")).thenReturn(op);
        return new ClusterComponentService(new ClusterComponentCatalog(), capability(DEFAULT_GROUPS),
                client, cache(), profileService("MANAGEMENT"), new ComponentRecipeCatalog(), ops, ClusterComponentServiceTest::unconfiguredRegistry);
    }

    private static ClusterComponentService svcWith(K8sComponentClient client, Map<String, List<String>> groups) {
        return new ClusterComponentService(new ClusterComponentCatalog(), capability(groups), client, cache(),
                profileService(), new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);
    }

    /**
     * 测试目录：只含一条纯 CRD 组件。
     * 生产目录 2026-10-19 起没有纯 CRD 组件（gateway-api 并入 istio），但 CRD 判据的能力要保留覆盖。
     */
    private static ClusterComponentCatalog crdOnlyCatalog() {
        return new ClusterComponentCatalog() {
            @Override
            public List<ComponentDef> all() {
                return List.of(new ComponentDef("crd-demo", "CRD Demo", "gateway.networking.k8s.io",
                        List.of(new ComponentProbe(null, "crd", null,
                                "gateways.gateway.networking.k8s.io",
                                "gateway.networking.k8s.io/bundle-version")),
                        List.of("routes")));
            }
        };
    }

    private static ClusterComponentService svcWithCatalog(ClusterComponentCatalog catalog,
                                                          List<WorkloadProbeResultDTO> results,
                                                          Map<String, List<String>> groups) {
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(results);
        return new ClusterComponentService(catalog, capability(groups), client, cache(), profileService(),
                new ComponentRecipeCatalog(), operationMapper(), ClusterComponentServiceTest::unconfiguredRegistry);
    }

    /** 画像：测试固定 BUSINESS（metrics-server 的 recipe 两个画像相同，但版本列表要走画像取） */
    @Test
    void harborIsNotListedOnBusinessClusters() {
        // Harbor **只在管理集群装**：业务集群的镜像来源自动回退到管理集群那一个。
        // 业务集群上列出来会显示「缺它 → 镜像仓库不可用」，而那句话在业务集群上是错的（2026-10-29 用户定）
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));

        ClusterComponentService biz = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService("BUSINESS"),
                new ComponentRecipeCatalog(),
                mock(PlatformComponentOperationMapper.class), ClusterComponentServiceTest::unconfiguredRegistry);
        assertThat(biz.status("c1")).extracting(ComponentStatusDTO::getCode)
                .doesNotContain("harbor")
                .contains("metrics-server");

        ClusterComponentService mgmt = new ClusterComponentService(new ClusterComponentCatalog(),
                capability(DEFAULT_GROUPS), client, cache(), profileService("MANAGEMENT"),
                new ComponentRecipeCatalog(),
                mock(PlatformComponentOperationMapper.class), ClusterComponentServiceTest::unconfiguredRegistry);
        assertThat(mgmt.status("c1")).extracting(ComponentStatusDTO::getCode)
                .contains("harbor");
    }

    @Test
    void businessRegistryFlagFollowsSelectedSourceWithoutChangingLocalHarborHealth() {
        ClusterService clusters = profileService("BUSINESS");
        when(clusters.managementClusterId()).thenReturn("mgmt");
        HarborRegistryService harbor = mock(HarborRegistryService.class);
        when(harbor.harborHost("mgmt")).thenReturn("private.example");
        ImageRegistryService registry = new ImageRegistryService(clusters, harbor);
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService biz = new ClusterComponentService(new ClusterComponentCatalog(), capability(DEFAULT_GROUPS),
                client, cache(), clusters, new ComponentRecipeCatalog(), operationMapper(), () -> registry);

        when(harbor.imageSourceGate("private.example")).thenReturn(new HarborInstallLocator.Gate(null, "Harbor 部分就绪"));
        ComponentFlagDTO flag = biz.flags("c1").get("container-registry");
        assertThat(flag.available()).isTrue();
        assertThat(flag.warning()).isEqualTo("Harbor 部分就绪");
        assertThat(flag.missing()).isEmpty();
        assertThat(flag.toString()).doesNotContain("private.example", "mgmt");
        assertThat(biz.localRegistryFlag("c1").available()).isFalse();

        when(harbor.imageSourceGate("private.example")).thenReturn(new HarborInstallLocator.Gate("Harbor 未就绪", null));
        ComponentFlagDTO blocked = biz.flags("c1").get("container-registry");
        assertThat(blocked.available()).isFalse();
        assertThat(blocked.reason()).isEqualTo("Harbor 未就绪");
        assertThat(blocked.warning()).isNull();

        when(clusters.imageRegistryHost("c1")).thenReturn("https://external.test/");
        when(harbor.imageSourceGate("external.test")).thenReturn(HarborInstallLocator.Gate.CLEAR);
        Map<String, ComponentFlagDTO> healthy = biz.flags("c1");
        assertThat(healthy.get("container-registry").available()).isTrue();
        assertThat(healthy.get("container-registry").warning()).isNull();

        when(harbor.imageSourceGate("external.test")).thenThrow(new IllegalStateException("external.test"));
        Map<String, ComponentFlagDTO> failed = biz.flags("c1");
        assertThat(failed.get("container-registry").available()).isFalse();
        assertThat(failed.get("container-registry").reason()).contains("重新探测").doesNotContain("external.test");
        assertThat(failed.get("ipam")).isEqualTo(healthy.get("ipam"));
    }

    @Test
    void managementRegistryChecksLocalReplicasWhileBusinessWithoutSourceReportsMissingConfiguration() {
        ClusterComponentService management = managementWithReplicas(p -> "harbor-registry".equals(p.name()) ? 1 : 2, 2);
        ComponentFlagDTO local = management.localRegistryFlag("c1");
        assertThat(local.available()).isTrue();
        assertThat(local.warning()).isNotBlank();
        assertThat(management.flags("c1").get("container-registry")).isEqualTo(local);
        K8sComponentClient client = mock(K8sComponentClient.class);
        when(client.probe(anyString(), any())).thenReturn(aligned(List.of()));
        ClusterComponentService biz = svcWith(client, DEFAULT_GROUPS);
        assertThat(biz.flags("c1").get("container-registry").reason()).contains("未配置");
    }

    private static ImageRegistryService unconfiguredRegistry() {
        return new ImageRegistryService(mock(ClusterService.class), mock(HarborRegistryService.class));
    }

    private static ClusterService profileService() {
        return profileService("BUSINESS");
    }

    private static ClusterService profileService(String profile) {
        ClusterService s = mock(ClusterService.class);
        when(s.requireProfile("c1")).thenReturn(profile);
        when(s.probeState("c1")).thenReturn(new ClusterService.ProbeState(1, 0));
        return s;
    }

    private static ClusterCapabilityService capability(Map<String, List<String>> groups) {
        ClusterCapabilityService capability = mock(ClusterCapabilityService.class);
        when(capability.groups("c1")).thenReturn(groups);
        return capability;
    }

    /** 默认没有操作记录（Mockito 对 List 返回值默认给空集合） */
    private static PlatformComponentOperationMapper operationMapper() {
        return mock(PlatformComponentOperationMapper.class);
    }

    /** 一条覆盖项：{@code namespace}+deployment。其余组件一律"没找到"。 */
    private static WorkloadProbeResultDTO probe(String ns, boolean found, Integer ready, Integer desired, String version) {
        return probe(ns, found, ready, desired, version, null);
    }

    private static WorkloadProbeResultDTO probe(String ns, boolean found, Integer ready, Integer desired,
                                                String version, String error) {
        WorkloadProbeResultDTO r = new WorkloadProbeResultDTO();
        r.setNamespace(ns);
        r.setKind("deployment");
        r.setFound(found);
        r.setReady(ready);
        r.setDesired(desired);
        r.setVersion(version);
        r.setError(error);
        r.setDetail(found ? ready + "/" + desired + " 就绪" : "在平台已知的位置（" + ns + "）没有找到");
        return r;
    }

    /**
     * 把覆盖项贴回**目录顺序**的完整结果表 —— 服务按目标顺序回收结果，
     * 所以夹具必须回一条对齐的列表。这里按 (ns,kind) 批量覆盖，区分同类工作负载时用 managementWithReplicas。
     */
    private static List<WorkloadProbeResultDTO> aligned(List<WorkloadProbeResultDTO> overrides) {
        List<WorkloadProbeResultDTO> out = new ArrayList<>();
        for (ComponentDef def : new ClusterComponentCatalog().all()) {
            for (ComponentProbe p : def.probes()) {
                WorkloadProbeResultDTO hit = overrides.stream()
                        .filter(o -> Objects.equals(o.getNamespace(), p.namespace())
                                && Objects.equals(o.getKind(), p.kind()))
                        .findFirst().orElse(null);
                if (hit != null) {
                    out.add(hit);
                    continue;
                }
                WorkloadProbeResultDTO miss = new WorkloadProbeResultDTO();
                miss.setNamespace(p.namespace());
                miss.setKind(p.kind());
                miss.setFound(false);
                miss.setDetail("crd".equals(p.kind())
                        ? "集群内没有找到 CRD " + p.name()
                        : "在平台已知的位置（" + p.namespace() + "）没有找到");
                out.add(miss);
            }
        }
        for (ClusterComponentService.FeatureProbe feature : ClusterComponentService.FEATURE_PROBES) {
            WorkloadProbeResultDTO item = probe(feature.target().namespace(), true, 1, 1, null);
            item.setKind(feature.target().kind());
            item.setName(feature.target().name());
            out.add(item);
        }
        ComponentProbe operator = ClusterComponentService.TIGERA_OPERATOR;
        out.add(overrides.stream().filter(r -> operator.namespace().equals(r.getNamespace())).findFirst()
                .orElseGet(() -> probe(operator.namespace(), false, null, null, null)));
        for (ClusterComponentService.FeatureProbe coverage : ClusterComponentService.COVERAGE_PROBES) {
            WorkloadProbeResultDTO item = probe(coverage.target().namespace(), true, 1, 1, null);
            item.setKind(coverage.target().kind());
            item.setName(coverage.target().name());
            out.add(item);
        }
        return out;
    }

    private static ComponentStatusDTO find(List<ComponentStatusDTO> all, String code) {
        return all.stream().filter(s -> s.getCode().equals(code)).findFirst()
                .orElseThrow(() -> new AssertionError("没有组件 " + code));
    }

    /** 一条 CRD 判据的结果（namespace 为 null） */
    private static WorkloadProbeResultDTO probeCrd(String crdName, String version) {
        WorkloadProbeResultDTO r = new WorkloadProbeResultDTO();
        r.setKind("crd");
        r.setName(crdName);
        r.setFound(true);
        r.setVersion(version);
        r.setDetail("已安装（CRD）");
        return r;
    }

    private static WorkloadProbeResultDTO probeCrdMissing(String crdName) {
        WorkloadProbeResultDTO r = new WorkloadProbeResultDTO();
        r.setKind("crd");
        r.setName(crdName);
        r.setFound(false);
        r.setDetail("没有找到 CRD " + crdName);
        return r;
    }

    /** 一条"多命中"结果（detail 原样透传用） */
    private static WorkloadProbeResultDTO probeWithDetail(String ns, String detail) {
        WorkloadProbeResultDTO r = probe(ns, true, 1, 1, "1.30.3");
        r.setDetail(detail);
        return r;
    }

    /** 带存储语义的 RedisJsonCache（mock 的 StringRedisTemplate 自身不存值） */
    private static RedisJsonCache cache() {
        return cacheOver(new HashMap<>());
    }

    private static RedisJsonCache cacheOver(Map<String, String> store) {
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        when(ops.multiGet(ArgumentMatchers.anyList())).thenAnswer(inv ->
                inv.<List<String>>getArgument(0).stream().map(store::get).toList());
        // 两次脚本分别模拟采样时分配顺序和完成时的原子比较写入，多个实例共享同一份存储。
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), ArgumentMatchers.anyList(),
                anyString(), anyString())).thenAnswer(inv -> {
            String marker = inv.<List<String>>getArgument(1).getFirst();
            long lowerBound = Long.parseLong(inv.getArgument(2, String.class));
            return Long.parseLong(store.compute(marker, (key, last) ->
                    Long.toString(last == null ? lowerBound : Math.max(lowerBound, Long.parseLong(last) + 1))));
        });
        when(redis.execute(ArgumentMatchers.<RedisScript<Long>>any(), ArgumentMatchers.anyList(),
                anyString(), anyString(), anyString())).thenAnswer(inv -> {
            List<String> keys = inv.getArgument(1);
            if (!Objects.equals(store.get(keys.getFirst()), inv.getArgument(2))) {
                return 0L;
            }
            store.put(keys.getLast(), inv.getArgument(3));
            return 1L;
        });
        return new RedisJsonCache(redis, JsonMapper.builder().build());
    }

    /** 整批失败和单项错误都保持 UNKNOWN，状态详情和日志不能透传远端正文。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void probeFailuresDoNotExposeClusterMessages(CapturedOutput output) {
        ClusterComponentService batch = svcThrowingWithGroups(new IllegalStateException("r12-private-batch"),
                Map.of("gateway.networking.k8s.io", List.of("v1")));
        ClusterComponentService single = svc(List.of(probe("kube-system", false, null, null, null, "r12-private-item")));
        for (ClusterComponentService service : List.of(batch, single)) {
            ComponentStatusDTO status = find(service.status("c1"), "metrics-server");
            assertThat(status.getState()).isEqualTo("UNKNOWN");
            assertThat(status.getDetail()).contains("探测失败").doesNotContain("r12-private");
        }
        assertThat(output.getAll()).doesNotContain("r12-private");
    }
}
