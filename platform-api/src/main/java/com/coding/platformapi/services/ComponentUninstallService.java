package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.install.ComponentInstallHandler;
import com.coding.platformapi.components.install.InstallHistory;
import com.coding.platformapi.components.install.UninstallPlan;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerUnauthorizedException;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentUninstallPreview;
import com.coding.platformapi.services.ComponentOperationGuard.Watch;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 只读卸载预检和提交复核。发布和影响说明来自已有组件处理器，执行面独立检查集群现场。 */
@Service
@Slf4j
@RequiredArgsConstructor
public class ComponentUninstallService {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Set<String> INSTALL_ACTIONS = Set.of("INSTALL", "UPGRADE", "EDIT");

    private final PlatformComponentOperationMapper mapper;
    private final K8sComponentClient client;
    private final ComponentRecipeCatalog recipes;
    private final ClusterService clusters;
    private final Map<String, ComponentInstallHandler> handlers;
    private final ComponentOperationGuard guard;

    /**
     * 确认可提交时才保留执行面版本供下发。页面只拿到绑定目标集群和历史记录的确认摘要。
     *
     * @param preview 确认页内容
     * @param watch 集群和依赖操作版本
     * @param fromVersion 当前有效安装的版本，首次安装失败时为空
     * @param resourceRevision 执行面现场版本
     */
    record Checked(ComponentUninstallPreview preview, Watch watch, String fromVersion, String resourceRevision) {
        /** 执行参数只取经过复核的固定发布、确认名称和现场版本。 */
        List<ReleaseInstallSpecDTO> specs() {
            Map<String, Object> confirmation = Map.of("confirmRelease", preview.confirmRelease(),
                    "uninstallRevision", resourceRevision);
            return preview.releases().stream().map(target -> target.spec(confirmation)).toList();
        }
    }

    /** 预检只给出可确认的完整范围或明确的阻断原因。身份过期仍由原有认证路径处理。 */
    ComponentUninstallPreview preview(ComponentUninstallPreview.Query query) {
        String clusterId = query.clusterId();
        String code = query.componentCode();
        try {
            String profile = clusters.requireProfile(clusterId);
            // 预检和正式提交使用同一个检查入口，不能只凭缓存的支持列表决定能否卸载。
            return check(clusterId, code, recipes.recipeOf(code, profile)).preview();
        } catch (K8sServerUnauthorizedException unauthorized) {
            throw unauthorized;
        } catch (RuntimeException failure) {
            log.warn("组件卸载预检未通过", FailureDiagnostics.diagnostic(failure));
            String reason = FailureDiagnostics.businessMessage(failure, "无法完成卸载预检，请核对集群连接和组件状态");
            return new ComponentUninstallPreview(clusterId, null, code, List.of(), null, null, null, null, reason);
        }
    }

    /** 对提交值只接受精确的确认名称和预检版本。重新读取的发布范围或历史记录有变化必须重新确认。 */
    Checked confirm(ComponentApplyRequest request, ComponentRecipe recipe) {
        Map<String, Object> values = request.getEditableValues();
        if (values == null || !(values.get("confirmRelease") instanceof String name) || name.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请确认要卸载的发布名称");
        }
        if (values.size() != 2 || !(values.get("uninstallRevision") instanceof String revision)
                || !revision.matches("[0-9a-f]{64}")) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请先完成卸载预检再提交确认");
        }
        // 所有条件按提交时的现场状态复核，不把浏览器传入的摘要当成授权。
        Checked current = check(request.getClusterId(), request.getComponentCode(), recipe);
        if (!name.equals(current.preview().confirmRelease()) || !revision.equals(current.preview().revision())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "卸载确认名称不符或目标已变化，请重新预检");
        }
        return current;
    }

    private Checked check(String clusterId, String code, ComponentRecipe recipe) {
        if (recipe == null || !recipe.supportedActions().contains(ComponentAction.UNINSTALL)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该组件不支持卸载");
        }
        ComponentInstallHandler handler = handlers.get(code);
        UninstallPlan plan = handler == null ? null : handler.uninstallPlan(recipe);
        if (plan == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少组件卸载保护，不能卸载");
        }
        // 组件声明删除顺序，公共流程核对配方是否含遗漏、重复或单独下发的资源。
        plan.validate(recipe);
        // 先记录版本并检查反向依赖，确保探测期间发生的操作也能在登记时识别。
        Watch watch = guard.observe(clusterId, code, recipe, true);
        // 平台操作记录仅用于确认本轮安装来源，真实发布归属仍需由执行面核实。
        String fromVersion = requireInstallation(watch, plan.targets());
        // 有些画布在运行前不创建集群对象，预检和确认均需核对平台台账。
        handler.requireUnused(clusterId);
        String clusterName = clusters.requireName(clusterId);
        // 不传表单、凭据或用户提供的发布名；任一检查未完成都不生成确认版本。
        String resourceRevision = inspectReleases(clusterId, code, plan.targets());
        String revision = ComponentUninstallCheck.digest(JSON.writeValueAsString(
                List.of(clusterId, clusterName, code, recipe.profile(), plan, watch.versions(), resourceRevision)));
        ComponentUninstallPreview preview = new ComponentUninstallPreview(clusterId, clusterName, code,
                plan.targets(), plan.impact(), plan.retained(), plan.confirmRelease(), revision, null);
        return new Checked(preview, watch, fromVersion, resourceRevision);
    }

    /** 允许平台首次发布后验收失败时清理，取消、外部复用或已卸载的历史不能单独证明归属。 */
    private String requireInstallation(Watch watch, List<ComponentUninstallTarget> targets) {
        String clusterId = watch.clusterId();
        String code = watch.code();
        PlatformComponentOperation installed = InstallHistory.installation(mapper.selectLatestSuccess(clusterId, code));
        PlatformComponentOperation source = installed;
        if (source == null && mapper.countAttempted(clusterId, code) > 0) {
            // 失败卸载不遮住安装计划，成功卸载之前的尝试已被查询排除。
            source = mapper.selectLatestAttempt(clusterId, code);
        }
        if (source == null || source.getAction() == null || !INSTALL_ACTIONS.contains(source.getAction())
                || !watch.versions().containsKey(code) || !watch.profile().equals(source.getProfile())
                || source.getReleaseNames() == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "没有可核实的平台安装记录，不能卸载");
        }
        Set<String> releases;
        try {
            releases = new HashSet<>(Arrays.asList(JSON.readValue(source.getReleaseNames(), String[].class)));
        } catch (RuntimeException invalid) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "无法核实平台发布记录，不能卸载", invalid);
        }
        if (!releases.equals(new HashSet<>(targets.stream().map(ComponentUninstallTarget::releaseName).toList()))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "平台安装记录与本次固定发布不符，不能卸载");
        }
        return installed == null ? null : installed.getToVersion();
    }

    /** 禁止将空响应、残缺的版本或带阻断原因的响应视为通过。 */
    private String inspectReleases(String clusterId, String code, List<ComponentUninstallTarget> targets) {
        List<ReleaseInstallSpecDTO> specs = targets.stream().map(target -> target.spec(Map.of())).toList();
        ComponentUninstallCheck check;
        try {
            check = client.uninstallPreflight(clusterId, code, specs);
        } catch (CloudPlatformException failure) {
            throw failure;
        } catch (RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "组件卸载预检失败，请核对集群连接", failure);
        }
        if (check != null && check.blockReason() != null && !check.blockReason().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, check.blockReason());
        }
        if (check == null || check.blockReason() != null || check.revision() == null
                || !check.revision().matches("[0-9a-f]{64}")) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "未取得完整的卸载预检结果，请重新探测");
        }
        return check.revision();
    }
}
