package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedUninstall;
import com.coding.k8sserver.helm.HelmResult;
import io.fabric8.kubernetes.client.KubernetesClient;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** 单次条件卸载。每轮重新读取全部依赖，确认摘要只包含发布历史和受管对象的身份版本。 */
final class ConditionalUninstall implements ManagedUninstall {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KubernetesClientFactory factory;
    private final String cluster;
    private final ComponentReleaseGuard guard;
    private final Consumer<UninstallResources> check;
    private final boolean businessOnly;
    private String checkedRevision;
    private Consumer<Runnable> preparation;
    private String warning;

    ConditionalUninstall(KubernetesClientFactory factory, ComponentInstallRequestDTO request,
                         ComponentUninstallTarget target, String chartName, Consumer<UninstallResources> check) {
        this(factory, request, target, chartName, false, check);
    }

    ConditionalUninstall(KubernetesClientFactory factory, ComponentInstallRequestDTO request,
                         ComponentUninstallTarget target, String chartName, boolean businessOnly,
                         Consumer<UninstallResources> check) {
        this.businessOnly = businessOnly;
        this.factory = factory;
        this.cluster = request.getClusterId();
        this.guard = new ComponentReleaseGuard(request.getComponentCode(), chartName, target);
        this.check = check;
    }

    @Override
    public String revision() {
        // 用户预检和执行面的批次校验分别创建本对象，禁止跨操作复用版本。
        checkedRevision = snapshot();
        return checkedRevision;
    }

    @Override
    public HelmResult uninstall(Supplier<HelmResult> helm) {
        // 获取凭据后再查一次依赖与发布，避免确认后的新增使用者和同名重建绕过校验。
        if (checkedRevision == null || !checkedRevision.equals(snapshot())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件发布已变化，请重新预检");
        }
        HelmResult result = helm.get();
        if (result != null && result.ok()) {
            warning = null;
        }
        return result;
    }

    @Override
    public boolean prepareRemoval(Runnable recheck) {
        if (preparation == null) {
            return false;
        }
        // 即使后续 Helm 报错也要提示已开始清理，避免把部分成功误报为未执行。
        warning = "已开始清理控制器配置，请核对现场，必要时通过平台升级恢复配置";
        preparation.accept(recheck);
        return true;
    }

    @Override
    public String uninstallWarning() {
        return warning;
    }

    private void requireProfile() {
        if (businessOnly && !factory.isBusinessCluster(cluster)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "仅允许在已确认的业务集群卸载该组件");
        }
    }

    private String snapshot() {
        // 使用登记画像，禁止用篡改的请求把管理集群当成业务集群。
        requireProfile();
        KubernetesClient client = factory.getAdminClient(cluster);
        // 从实际发布记录读取 Helm 将要删除的对象，不能拿当前版本的模板替代旧发布。
        HelmUninstallManifest release = HelmUninstallManifest.read(client, cluster, guard);
        // 各组件按自身允许的资源范围核对现场，读不到的依赖不能当作空集合。
        UninstallResources resources = new UninstallResources(client, guard, release.objects());
        check.accept(resources);
        // 只保留最后一轮复核通过的清理动作。预检和摘要比较一律不执行写入。
        preparation = resources.preparation() == null ? null : recheck -> {
            // 每次写入前再次查验，避免上一步等待终结器期间切换权限、发布或集群。
            resources.preparation().accept(() -> {
                recheck.run();
                verifyTarget(client, release);
            });
            verifyTarget(client, release);
        };
        // 快照不包含清单正文、凭据和业务资源数据。
        return ComponentUninstallCheck.digest(JSON.writeValueAsString(
                List.of(release.history(), resources.versions(), resources.observed())));
    }

    private void verifyTarget(KubernetesClient client, HelmUninstallManifest release) {
        requireProfile();
        // 等待控制器期间若发生发布切换，即使目标同名也不能继续卸载。
        if (!release.history().equals(HelmUninstallManifest.read(client, cluster, guard).history())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件发布已变化，未启动 Helm");
        }
    }
}
