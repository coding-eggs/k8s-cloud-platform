package com.coding.platformapi.images;

import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.HarborRegistryService;
import com.coding.platformapi.registry.HarborInstallLocator;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 镜像来源解析：地址取「集群列 &gt; Harbor 安装记录 &gt; 平台默认」，开关关掉就完全退回官方。
 */
class ImageRegistryServiceTest {

    private final ClusterService cluster = mock(ClusterService.class);
    private final HarborRegistryService harbor = mock(HarborRegistryService.class);

    private ImageRegistryService service(String defaultHost, String defaultProject, boolean enabled) {
        ImageRegistryService svc = new ImageRegistryService(cluster, harbor);
        svc.defaultHost = defaultHost;
        svc.defaultProject = defaultProject;
        svc.enabled = enabled;
        return svc;
    }

    @Test
    void clusterColumnsWinOverEverythingElse() {
        when(cluster.imageRegistryHost("c1")).thenReturn("10.0.0.9:4443");
        when(cluster.imageRegistryProject("c1")).thenReturn(null);   // 空 → 用默认项目名

        ImageRegistry registry = service("h:443", "platform", true).resolve("c1");

        assertThat(registry.host()).isEqualTo("10.0.0.9:4443");
        assertThat(registry.project()).isEqualTo("platform");
    }

    @Test
    void unhealthyManagedRegistryRejectsExplicitSelectionAndDoesNotRewriteAutomaticSources() {
        when(harbor.harborHost("c1")).thenReturn("harbor.test");
        when(harbor.imageSourceIssue("harbor.test")).thenReturn("Harbor 运行异常");
        ImageRegistryService svc = service("", "platform", true);
        assertThatThrownBy(() -> svc.requirePlatform("c1")).hasMessageContaining("Harbor 运行异常");
        assertThat(svc.resolve("c1")).isEqualTo(ImageRegistry.OFFICIAL);
    }

    @Test
    void degradedManagementHarborRemainsAvailableAndItsWarningFollowsTheSelectedHost() {
        when(cluster.managementClusterId()).thenReturn("mgmt");
        when(harbor.harborHost("mgmt")).thenReturn("harbor.test");
        HarborInstallLocator.Gate degraded = new HarborInstallLocator.Gate(null, "Harbor 部分就绪");
        when(harbor.imageSourceGate("harbor.test")).thenReturn(degraded);
        ImageRegistryService svc = service("", "platform", true);
        assertThat(svc.platformSource("biz")).isEqualTo(
                new ImageRegistryService.PlatformSource("管理集群 Harbor", degraded));
        verify(harbor).imageSourceGate("harbor.test");
        svc.requirePlatform("biz");
        assertThat(svc.rewrite("biz", "redis:7", ImageSource.PLATFORM))
                .isEqualTo("harbor.test/platform/docker.io/library/redis:7");

        when(cluster.imageRegistryHost("biz")).thenReturn("https://external.test/");
        when(harbor.imageSourceGate("external.test")).thenReturn(HarborInstallLocator.Gate.CLEAR);
        assertThat(svc.platformSource("biz")).isEqualTo(
                new ImageRegistryService.PlatformSource("集群指定的镜像仓库", HarborInstallLocator.Gate.CLEAR));
    }

    @Test
    void adminSourceLabelTracksLocalAndDefaultFallbacks() {
        ImageRegistryService svc = service("default.test", "", true);
        when(harbor.imageSourceGate("default.test")).thenReturn(HarborInstallLocator.Gate.CLEAR);
        assertThat(svc.platformSource("c1").label()).isEqualTo("平台默认镜像仓库");
        when(harbor.harborHost("c1")).thenReturn("local.test");
        when(harbor.imageSourceGate("local.test")).thenReturn(HarborInstallLocator.Gate.CLEAR);
        assertThat(svc.platformSource("c1").label()).isEqualTo("本集群 Harbor");
    }

    @Test
    void failureReadingInstallRecordsOnlyBlocksThePlatformImageOption() {
        ImageRegistryService svc = service("default.test", "", true);
        when(harbor.harborHost("c1")).thenThrow(new IllegalStateException("sensitive.example"));
        ImageRegistryService.PlatformSource failed = svc.platformSource("c1");
        assertThat(failed.label()).isNull();
        assertThat(failed.gate().issue()).contains("重新探测").doesNotContain("sensitive.example");
        assertThat(failed.gate().warning()).isNull();
        assertThat(svc.rewrite("c1", "redis:7", ImageSource.OFFICIAL)).isEqualTo("redis:7");
    }

    @Test
    void invalidExplicitHostDoesNotSilentlySelectAnotherRegistry() {
        when(cluster.imageRegistryHost("c1")).thenReturn("https://");
        ImageRegistryService svc = service("default.test", "", true);
        assertThat(svc.platformGate("c1").issue()).contains("未配置");
        assertThat(svc.resolve("c1")).isEqualTo(ImageRegistry.OFFICIAL);
        verify(harbor, never()).harborHost("c1");
    }

    @Test
    void disabledImageSourceSkipsLookupAndOnlyReportsAnIssue() {
        ImageRegistryService svc = service("harbor.test", "", false);
        assertThat(svc.platformGate("c1").issue()).contains("未配置");
        assertThat(svc.platformGate("c1").warning()).isNull();
        verify(harbor, never()).imageSourceGate("harbor.test");
    }

    @Test
    void fallsBackToTheHarborInstallRecord() {
        when(cluster.imageRegistryHost("c1")).thenReturn(null);
        when(harbor.harborHost("c1")).thenReturn("harbor.ackcp.cloud");

        assertThat(service("", "platform", true).resolve("c1").host())
                .isEqualTo("harbor.ackcp.cloud");
    }

    @Test
    void businessClustersFallBackToTheManagementClustersHarbor() {
        // 业务集群**装不了 Harbor**（Harbor 只在平台自身所在集群上），所以它的镜像来源
        // 必须能从 MANAGEMENT 集群的安装记录推导出来，否则每个业务集群都得手工填一次地址
        when(cluster.imageRegistryHost("biz")).thenReturn(null);
        when(harbor.harborHost("biz")).thenReturn(null);
        when(cluster.managementClusterId()).thenReturn("mgmt");
        when(harbor.harborHost("mgmt")).thenReturn("harbor.ackcp.cloud");

        ImageRegistry registry = service("", "", true).resolve("biz");

        assertThat(registry.host()).isEqualTo("harbor.ackcp.cloud");
        assertThat(registry.project()).isEmpty();   // 留空 = 一上游一项目
    }

    @Test
    void disabledOrUnconfiguredMeansNoRewrite() {
        when(cluster.imageRegistryHost("c1")).thenReturn(null);
        when(harbor.harborHost("c1")).thenReturn(null);

        ImageRegistryService off = service("", "platform", false);
        assertThat(off.resolve("c1")).isEqualTo(ImageRegistry.OFFICIAL);
        assertThat(off.rewrite("c1", "redis:7", ImageSource.PLATFORM)).isEqualTo("redis:7");

        ImageRegistryService unset = service("", "platform", true);
        assertThat(unset.resolve("c1")).isEqualTo(ImageRegistry.OFFICIAL);
        assertThat(unset.rewrite("c1", "redis:7", ImageSource.PLATFORM)).isEqualTo("redis:7");
    }

    @Test
    void platformSourceRewritesAndOfficialLeavesAsIs() {
        when(cluster.imageRegistryHost("c1")).thenReturn(null);
        when(harbor.harborHost("c1")).thenReturn("harbor.ackcp.cloud");
        ImageRegistryService svc = service("", "platform", true);

        assertThat(svc.rewrite("c1", "redis:7", ImageSource.PLATFORM))
                .isEqualTo("harbor.ackcp.cloud/platform/docker.io/library/redis:7");
        assertThat(svc.rewrite("c1", "redis:7", ImageSource.OFFICIAL)).isEqualTo("redis:7");
        assertThat(svc.rewrite("c1", null, ImageSource.PLATFORM)).isNull();
    }

    @Test
    void emptyProjectMeansOneProjectPerUpstream() {
        when(cluster.imageRegistryHost("c1")).thenReturn(null);
        when(harbor.harborHost("c1")).thenReturn("harbor.ackcp.cloud");

        assertThat(service("", "", true).rewrite("c1", "quay.io/opstree/redis:v7.0.15", ImageSource.PLATFORM))
                .isEqualTo("harbor.ackcp.cloud/quay.io/opstree/redis:v7.0.15");
    }

    @Test
    void httpSchemeOnTheRecordIsStripped() {
        when(cluster.imageRegistryHost("c1")).thenReturn("https://harbor.ackcp.cloud/");
        when(cluster.imageRegistryProject("c1")).thenReturn(null);

        assertThat(service("", "platform", true).resolve("c1").host()).isEqualTo("harbor.ackcp.cloud");
    }
}
