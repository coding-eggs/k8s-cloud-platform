package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.models.pipeline.PipelineCacheStatusDTO;
import com.coding.common.models.pipeline.TektonSchedulingDTO;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.models.ComponentFlagDTO;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.mockito.Mockito;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证历史运行的保留期限及功能可用性限制。 */
class PipelineRetentionAndCapabilityTest {

    // ---- 保留清理 ----

    private final PlatformPipelineRunMapper runMapper = mock(PlatformPipelineRunMapper.class);
    private final PlatformPipelineRunLogMapper logMapper = mock(PlatformPipelineRunLogMapper.class);
    private final PipelineRetentionService retention =
            new PipelineRetentionService(runMapper, logMapper, 90);

    private static PlatformPipelineRun run(String id) {
        PlatformPipelineRun r = new PlatformPipelineRun();
        r.setId(id);
        return r;
    }

    @Test
    void purgesRunsOlderThanTheRetentionWindowAndTheirLogs() {
        Instant now = Instant.parse("2026-10-15T00:00:00Z");
        when(runMapper.selectCompletedBefore("2026-07-17T00:00:00Z"))
                .thenReturn(List.of(run("r1"), run("r2")));

        int n = retention.purge(now);

        assertThat(n).isEqualTo(2);
        verify(logMapper).deleteByRunIds(List.of("r1", "r2"));
        verify(runMapper).deleteByIds(List.of("r1", "r2"));
    }

    @Test
    void theLogsAreDeletedBeforeTheRuns() {
        // 本仓不加外键，级联靠代码 —— 顺序反了就会留下没人认领的日志行
        when(runMapper.selectCompletedBefore(anyString())).thenReturn(List.of(run("r1")));

        retention.purge(Instant.parse("2026-10-15T00:00:00Z"));

        InOrder o = Mockito.inOrder(logMapper, runMapper);
        o.verify(logMapper).deleteByRunIds(any());
        o.verify(runMapper).deleteByIds(any());
    }

    @Test
    void ninetyDaysAgoIsTheBoundaryNotEightyNine() {
        // 截止点必须正好是 now - 90 天（89 天前的留在库里）
        retention.purge(Instant.parse("2026-10-15T00:00:00Z"));
        verify(runMapper).selectCompletedBefore("2026-07-17T00:00:00Z");
    }

    @Test
    void nothingToPurgeMeansNoDeletesAtAll() {
        when(runMapper.selectCompletedBefore(anyString())).thenReturn(List.of());

        assertThat(retention.purge(Instant.parse("2026-10-15T00:00:00Z"))).isZero();
        verify(logMapper, never()).deleteByRunIds(any());
        verify(runMapper, never()).deleteByIds(any());
    }

    // ---- capability 门控 ----

    private final ClusterComponentService componentService = mock(ClusterComponentService.class);
    private final K8sPipelineClient k8s = mock(K8sPipelineClient.class);
    private final StorageClassService storageClasses = mock(StorageClassService.class);
    private final PipelineCapabilityService capability =
            new PipelineCapabilityService(componentService, k8s, storageClasses);

    /** Tekton 那一半现在读组件旗标（收口后单一出处） */
    private void tekton(boolean available) {
        when(componentService.flags("c1")).thenReturn(Map.of("ci",
                new ComponentFlagDTO(available, available ? null : "缺 Tekton Pipelines",
                        available ? List.of() : List.of("Tekton Pipelines"))));
    }

    private static StorageClassProvisionerDTO sc(String provisioner) {
        StorageClassProvisionerDTO d = new StorageClassProvisionerDTO();
        d.setName("sc-" + provisioner.hashCode());
        d.setProvisioner(provisioner);
        return d;
    }

    @Test
    void partialTektonAndDefaultWorkspaceOnlyWarnUnlessARequiredServiceStops() {
        when(componentService.flags("c1")).thenReturn(Map.of("ci",
                new ComponentFlagDTO(true, null, List.of(), "Tekton 部分就绪（1/2）")));
        StorageClassProvisionerDTO workspace = sc("nfs.csi.k8s.io");
        workspace.setIsDefault(true);
        workspace.setWarning("NFS 节点部分就绪（3/4）");
        StorageClassProvisionerDTO unrelated = sc("external.csi");
        unrelated.setIsDefault(false);
        unrelated.setWarning("其他存储类");
        when(storageClasses.provisioners("c1")).thenReturn(List.of(workspace, unrelated));
        PipelineCapabilityService.Capability result = capability.available("c1");
        assertThat(result.available()).isTrue();
        assertThat(result.warning()).contains("1/2", "3/4").doesNotContain("其他");
        assertThat(result.reason()).isNull();
        capability.requireRun("c1");
        workspace.setUnavailableReason("卷供应控制器未就绪");
        PipelineCapabilityService.Capability blocked = capability.available("c1");
        assertThat(blocked.available()).isFalse();
        assertThat(blocked.reason()).contains("未就绪");
        assertThat(blocked.warning()).isNull();
    }

    @Test
    void withoutTektonTheFeatureIsUnavailableWithAReason() {
        tekton(false);

        PipelineCapabilityService.Capability c = capability.available("c1");

        assertThat(c.available()).isFalse();
        assertThat(c.reason()).contains("Tekton");
        verify(storageClasses, never()).provisioners(anyString());
    }

    @Test
    void aMissingOrFailedProbeBlocksBeforeCheckingStorage() {
        assertThat(capability.available("c1").reason()).contains("重新探测");
        when(componentService.flags("c1")).thenThrow(new IllegalStateException("unreachable"));
        Assertions.assertThatThrownBy(() -> capability.requireRun("c1"))
                .hasMessageContaining("Tekton").hasMessageContaining("重新探测");
        verify(storageClasses, never()).provisioners(anyString());
    }

    @Test
    void aHealthyAlternativeCannotMaskTheBrokenDefaultWorkspaceDriver() {
        tekton(true);
        StorageClassProvisionerDTO broken = sc("driver.longhorn.io");
        broken.setIsDefault(true);
        broken.setUnavailableReason("Longhorn 未安装");
        when(storageClasses.provisioners("c1")).thenReturn(List.of(sc("local.path"), broken));
        Assertions.assertThatThrownBy(() -> capability.requireRun("c1"))
                .hasMessageContaining("Longhorn 未安装");
        assertThat(capability.tektonUnavailableReason("c1")).isNull();
    }

    @Test
    void aNonDefaultClassWontProvisionTheImplicitWorkspace() {
        tekton(true);
        StorageClassProvisionerDTO other = sc("rancher.io/local-path");
        other.setIsDefault(false);
        when(storageClasses.provisioners("c1")).thenReturn(List.of(other));
        assertThat(capability.available("c1").reason()).contains("默认 StorageClass");
        other.setIsDefault(true);
        assertThat(capability.available("c1").available()).isTrue();
    }

    @Test
    void withoutADynamicStorageClassItIsUnavailableToo() {
        // 新建工作区要能动态供应卷。
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("kubernetes.io/no-provisioner")));

        PipelineCapabilityService.Capability c = capability.available("c1");

        assertThat(c.available()).isFalse();
        assertThat(c.reason()).contains("StorageClass");
    }

    @Test
    void withBothItIsAvailable() {
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("rancher.io/local-path")));

        assertThat(capability.available("c1").available()).isTrue();
    }

    @Test
    void theCacheStatusRidesAlongWithTheCapabilityAnswer() {
        // ⭐ 缓存状态**随 capability 一起回**：两者是同一类问题（环境给不给得了），
        //    页面本来就为后者发一次请求 —— 分成两个端点只是多一次往返、多一条权限行
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("rancher.io/local-path")));
        when(k8s.tektonScheduling("c1")).thenReturn(new TektonSchedulingDTO("pipelineruns", true));
        when(k8s.cacheStatus("c1", "t1", "ns1")).thenReturn(new PipelineCacheStatusDTO(
                true, true, "platform-pipeline-cache", "10Gi", null));

        PipelineCapabilityService.Capability c = capability.available("c1", "t1", "ns1");

        assertThat(c.available()).isTrue();
        assertThat(c.cache().ready()).isTrue();
        assertThat(c.cache().capacity()).isEqualTo("10Gi");
        assertThat(c.cache().prerequisiteOk()).as("集群前提那一行也要回").isTrue();
        assertThat(c.cache().prerequisite()).contains("pipelineruns");
    }

    @Test
    void aClusterWithoutCoschedulePipelinerunsReportsTheCacheAsUnusable() {
        // ⭐ 「卷好好地在那儿却用不了」—— 最容易让人以为平台坏了的那种形态。
        //    所以 exists 照实回 true、ready 为 false、并在前提那一行说清是配置的问题
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("rancher.io/local-path")));
        when(k8s.tektonScheduling("c1")).thenReturn(new TektonSchedulingDTO("workspaces", false));
        when(k8s.cacheStatus("c1", "t1", "ns1")).thenReturn(new PipelineCacheStatusDTO(
                true, true, "platform-pipeline-cache", "10Gi", null));

        PipelineCapabilityService.Capability c = capability.available("c1", "t1", "ns1");

        assertThat(c.available()).as("CI 照样能跑").isTrue();
        assertThat(c.cache().ready()).as("缓存用不了").isFalse();
        assertThat(c.cache().exists()).as("但卷是在的 —— 别谎报成没有").isTrue();
        assertThat(c.cache().prerequisiteOk()).isFalse();
        assertThat(c.cache().reason()).contains("pipelineruns");
    }

    @Test
    void aFailedCacheProbeDoesNotSinkTheCiGate() {
        // ⭐ 这两个概念的分界线：缓存关系到"快不快"（没了就每次重下依赖），CI 照样能跑。
        //    所以探不到只是不回那一段（前端显示「—」），绝不把 available 按下去
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("rancher.io/local-path")));
        when(k8s.tektonScheduling(anyString())).thenReturn(new TektonSchedulingDTO("pipelineruns", true));
        when(k8s.cacheStatus(anyString(), any(), anyString()))
                .thenThrow(new RuntimeException("cluster down"));

        PipelineCapabilityService.Capability c = capability.available("c1", "t1", "ns1");

        assertThat(c.available()).as("CI 仍然能跑").isTrue();
        assertThat(c.cache()).as("只是没有缓存那一段").isNull();
    }

    @Test
    void withoutANamespaceTheCacheIsNotEvenAsked() {
        // 门控要在**没有命名空间上下文**时也答得出来（这是它有意不校验归属的原因）——
        // 那就别去问缓存（问了必然失败，还要白打一次集群）
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("rancher.io/local-path")));

        PipelineCapabilityService.Capability c = capability.available("c1", "t1", null);

        assertThat(c.available()).isTrue();
        assertThat(c.cache()).isNull();
        verify(k8s, never()).cacheStatus(anyString(), any(), any());
    }

    @Test
    void aFailedProbeIsTreatedAsUnavailableNotAsAvailable() {
        // fail-closed：CI 跑起来卡在 PVC 绑定等待上，比"暂时不可用"更糟
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenThrow(new RuntimeException("cluster down"));

        assertThat(capability.available("c1").available()).isFalse();
    }

    @Test
    void aBlankProvisionerDoesNotCountAsDynamic() {
        tekton(true);
        when(storageClasses.provisioners(anyString())).thenReturn(List.of(sc("  ")));

        assertThat(capability.available("c1").available()).isFalse();
    }
}
