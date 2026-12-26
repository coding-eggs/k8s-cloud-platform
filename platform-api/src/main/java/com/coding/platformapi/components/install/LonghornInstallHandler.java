package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.images.ImageRegistry;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.images.ImageSource;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.services.ClusterService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

/** Longhorn 使用平台固定的发布，安装时校验磁盘计划，卸载时要求显式确认。 */
@Component("longhorn")
@RequiredArgsConstructor
public final class LonghornInstallHandler implements ComponentInstallHandler, ComponentInstallHandler.Prepared {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ClusterService clusterService;
    private final ImageRegistryService imageRegistry;
    private final K8sComponentClient client;

    @Override
    public Prepared prepareInputs(InstallForm form) {
        // 计划依赖本次可编辑值与历史快照，待升级归属和通用合并完成后再检查。
        return this;
    }

    @Override
    public List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
        InstallHistory history = form.history();
        Map<String, Object> editable = values.editable();
        ReleaseSpec release = form.recipe().releases().getFirst();
        PlatformComponentOperation baseline = history.baseline();
        // 用作基线的操作若为卸载，后续只能重新安装，不能升级或再次卸载。
        boolean owned = baseline != null && !"UNINSTALL".equals(baseline.getAction());
        if (!owned && !"INSTALL".equals(form.action())) {
            LonghornPlan.reject("没有平台安装 Longhorn 的记录");
        }
        Map<String, Object> parameters;
        if ("UNINSTALL".equals(form.action())) {
            if (editable == null || !LonghornPlan.RELEASE.equals(editable.get("confirmRelease"))) {
                LonghornPlan.reject("请确认要卸载的 Longhorn release 名称");
            }
            parameters = Map.of("confirmRelease", LonghornPlan.RELEASE);
        } else {
            // 本次可编辑参数携带磁盘计划，历史配置仅用于下面的兼容检查。
            LonghornPlan plan =
                    editable == null ? null : JSON.convertValue(editable.get("longhorn"), LonghornPlan.class);
            if (plan == null) {
                LonghornPlan.reject("请配置 Longhorn 节点与数据盘");
            }
            // 先校验本次节点、磁盘路径、副本数和预留比例。
            plan.validate();
            if (history.lastSuccess() != null) {
                // 升级可增加节点，不能移除原节点或修改磁盘路径、副本数和预留比例。
                plan.requireCompatible(savedLonghornPlan(values.previous()));
            }
            parameters = Map.of("platformLonghorn", JSON.convertValue(plan, Map.class));
        }
        // 只下发固定的主发布，避免通用合并携带旧的磁盘计划或卸载确认。
        return List.of(new ReleaseSpec(release.releaseName(), release.namespace(), release.chartCode(),
                release.chartVersion(), parameters, Map.of()).withAppVersion(release.appVersion()).asPrimary());
    }

    /** 已安装时必须能还原原有磁盘计划，避免用空配置绕过升级兼容性检查。 */
    private static LonghornPlan savedLonghornPlan(Map<String, Map<String, Object>> previousValues) {
        Object old = previousValues.getOrDefault(LonghornPlan.RELEASE, Map.of()).get("platformLonghorn");
        if (old == null) {
            LonghornPlan.reject("缺少原 Longhorn 磁盘配置，请先核对组件记录");
        }
        return JSON.convertValue(old, LonghornPlan.class);
    }

    /** 使用临时 Pod 检查 Longhorn 节点和数据盘。 */
    public LonghornPlan.Report preflight(LonghornPlan.Query query) {
        // 目标集群必须先配置画像，才检查节点与数据盘。
        clusterService.requireProfile(query.clusterId());
        if (query.plan() == null) {
            LonghornPlan.reject("请先选择节点和数据盘");
        }
        // 发起集群预检前，先校验节点、磁盘路径、副本数和预留比例。
        query.plan().validate();
        // 显式选择平台镜像源时，先确认本集群的平台仓库可用。
        if ("PLATFORM".equalsIgnoreCase(query.imageSource())) {
            imageRegistry.requirePlatform(query.clusterId());
        }
        // 平台来源使用该集群的仓库地址和项目。
        ImageRegistry registry = ImageSource.of(query.imageSource())
                == ImageSource.PLATFORM ? imageRegistry.resolve(query.clusterId())
                : ImageRegistry.OFFICIAL;
        // 把磁盘计划和选定的镜像仓库一起交给执行面预检。
        return client.longhornPreflight(new LonghornPlan.Probe(
                query.clusterId(), query.plan(), registry.host(), registry.project()));
    }
}
