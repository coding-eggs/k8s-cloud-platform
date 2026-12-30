package com.coding.k8sserver.components.install;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedUninstall;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.coding.k8sserver.components.install.ComponentReleaseInstaller.result;
import static com.coding.k8sserver.components.install.ComponentReleaseInstaller.status;

/** 已按组件编码选定生命周期的卸载流程。目标来自执行面，预检和实际执行分别读取集群。 */
@Slf4j
@RequiredArgsConstructor
final class ComponentUninstaller {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final HelmRunner helm;
    private final KubernetesClientFactory clientFactory;
    private final ComponentAuthorization authorization;
    private final ComponentLifecycle lifecycle;

    /**
     * 每条发布的检查结果仅在本次批次内生效。
     *
     * @param target 执行面确定的固定发布
     * @param managed 本次生命周期对象，负责占用检查及补偿
     * @param revision 预检通过时的资源版本
     */
    private record Checked(ComponentUninstallTarget target, ManagedUninstall managed, String revision) {}

    /** 不读取 Helm 凭据、不写开关，检查不完整时只返回阻断原因。 */
    ComponentUninstallCheck inspect(ComponentInstallRequestDTO request) {
        List<ComponentUninstallTarget> targets = requireTargets(request);
        try {
            authorization.checkCurrent(true);
            // 集群 ID 可在更新连接配置后指向另一套资源，确认范围必须绑定当前连接版本。
            long connection = clientFactory.enabledConnectionRevision(request.getClusterId());
            // 所有发布都必须通过检查，避免把部分结果当成整批确认依据。
            List<Checked> checked = checkAll(request, targets);
            checkConnection(request.getClusterId(), connection);
            return new ComponentUninstallCheck(revision(request, connection, checked), null);
        } catch (RuntimeException failure) {
            return new ComponentUninstallCheck(null, reason(failure));
        }
    }

    /** 整批复核通过才获取 Helm 凭据。任一项失败或权限被撤销，后续发布全部记为未执行。 */
    ComponentInstallResultDTO execute(ComponentInstallRequestDTO request) {
        List<ComponentUninstallTarget> targets = requireTargets(request);
        List<Checked> checked;
        String kubeconfig;
        long connection;
        try {
            authorization.checkCurrent(true);
            // 目标名称来自固定清单，缺少确认或预检版本时不访问集群。
            String expected = confirmation(request, targets.getFirst().releaseName());
            // 执行时重读所有发布的归属、业务占用和资源版本，覆盖任务排队期间的变化。
            connection = clientFactory.enabledConnectionRevision(request.getClusterId());
            checked = checkAll(request, targets);
            if (!expected.equals(revision(request, connection, checked))) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "组件发布已变化，请重新预检");
            }
            kubeconfig = clientFactory.adminKubeconfig(request.getClusterId());
            // 集群客户端和 Helm 配置分别读取，二者之间发生切换必须整批停止。
            checkConnection(request.getClusterId(), connection);
        } catch (RuntimeException failure) {
            return stopped(targets, new ArrayList<>(), reason(failure));
        }

        List<ReleaseStatusDTO> statuses = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        for (Checked item : checked) {
            // 逐项复核权限与版本，执行后保留该项的独立结果和需要人工处理的清理提示。
            ReleaseStatusDTO current = remove(item, request.getClusterId(), connection, kubeconfig, !statuses.isEmpty());
            statuses.add(current);
            if (!"SUCCESS".equals(current.getStatus())) {
                // 先前已完成发布的清理提示也要保留，不能被后续发布失败覆盖。
                return stopped(targets, statuses, withWarning(current.getMessage(), String.join("；", warnings)));
            }
            String warning = item.managed().uninstallWarning();
            if (warning != null && !warning.isBlank()) {
                warnings.add(warning);
            }
        }
        return result(true, warnings.isEmpty() ? null : String.join("；", warnings), statuses);
    }

    /** 执行面独立决定允许的发布及顺序。未注册、未声明、清单模式或重复目标均不执行。 */
    private List<ComponentUninstallTarget> requireTargets(ComponentInstallRequestDTO request) {
        if (request.actionType() != ComponentAction.UNINSTALL || request.getComponentCode() == null
                || request.getClusterId() == null || request.getClusterId().isBlank()
                || request.getReleases() == null || request.getReleases().isEmpty()
                || request.getReleases().stream().anyMatch(spec -> spec == null)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "组件卸载请求不完整");
        }
        // 所有动作都保留受保护发布的跨组件身份检查。
        LonghornLifecycle.matches(request);
        GpuOperatorLifecycle.checkIdentity(request);
        List<ComponentUninstallTarget> targets = lifecycle.uninstallTargets();
        if (targets.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该组件不支持卸载");
        }
        Iterator<ReleaseInstallSpecDTO> supplied = request.getReleases().iterator();
        Set<String> seen = new HashSet<>();
        for (ComponentUninstallTarget target : targets) {
            // 执行结果以发布名标识，跨命名空间同名也会造成记账歧义。
            if (!seen.add(target.releaseName()) || !supplied.hasNext()
                    || !target.matches(supplied.next())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "卸载目标与固定发布清单不符");
            }
        }
        if (supplied.hasNext()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "卸载目标与固定发布清单不符");
        }
        return targets;
    }

    /** 同一批次只能使用一个确认名和版本，不允许给后续发布单独替换参数。 */
    private static String confirmation(ComponentInstallRequestDTO request, String name) {
        Map<String, Object> values = request.getReleases().getFirst().getValues();
        if (values == null || !name.equals(values.get("confirmRelease"))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请确认要卸载的发布名称");
        }
        if (!(values.get("uninstallRevision") instanceof String revision) || revision.isBlank() || values.size() != 2
                || request.getReleases().stream().anyMatch(spec -> !values.equals(spec.getValues()))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少一致的卸载预检版本，请重新预检");
        }
        return revision;
    }

    private List<Checked> checkAll(ComponentInstallRequestDTO request, List<ComponentUninstallTarget> targets) {
        List<Checked> checked = new ArrayList<>();
        for (ComponentUninstallTarget target : targets) {
            // 生命周期负责识别外部发布和业务占用。预检阶段不得修改资源。
            ManagedUninstall managed = lifecycle.openUninstall(request, target);
            String revision = managed.revision();
            if (revision == null || revision.isBlank()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "无法核实组件资源版本，请重新预检");
            }
            checked.add(new Checked(target, managed, revision));
        }
        return checked;
    }

    /** 批次摘要只覆盖集群、组件、固定目标和版本，不序列化客户端或生命周期对象。 */
    private static String revision(ComponentInstallRequestDTO request, long connection, List<Checked> checked) {
        List<Object> snapshot = List.of(request.getClusterId(), connection, request.getComponentCode(),
                checked.stream().map(Checked::target).toList(), checked.stream().map(Checked::revision).toList());
        return ComponentUninstallCheck.digest(JSON.writeValueAsString(snapshot));
    }

    private void checkConnection(String clusterId, long connection) {
        if (clientFactory.enabledConnectionRevision(clusterId) != connection) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "集群连接已变化，请重新预检");
        }
    }

    private ReleaseStatusDTO remove(Checked item, String clusterId, long connection, String kubeconfig,
                                   boolean afterEarlierRelease) {
        ComponentUninstallTarget target = item.target();
        ReleaseInstallSpecDTO spec = target.spec(Map.of());
        try {
            authorization.checkCurrent(true);
            // 首项刚经整批检查，后续项等待过前面的 Helm 操作，须先重读现场版本。各项写入前仍由生命周期复查。
            if (afterEarlierRelease && !item.revision().equals(item.managed().revision())) {
                return status(spec, "SKIPPED", "组件发布已变化，请重新预检");
            }
        } catch (RuntimeException failure) {
            return status(spec, "SKIPPED", reason(failure));
        }
        HelmResult removed;
        try {
            // 生命周期完成写前检查后，在启动 Helm 的最后时刻再复核管理员身份。
            removed = item.managed().uninstall(() -> {
                authorization.checkCurrent(true);
                checkConnection(clusterId, connection);
                // 部分自定义资源须在控制器仍在线时完成清理。没有专项清理的组件不增加鉴权次数。
                if (item.managed().prepareRemoval(() -> recheckAfterCleanup(clusterId, connection))) {
                    recheckAfterCleanup(clusterId, connection);
                }
                // 只将当前发布声明的钩子等待时限传入 Helm，其他发布沿用默认行为。
                return invokeHelm(kubeconfig, target, item.managed().hookTimeout());
            });
        } catch (ComponentAuthorization.Denied denied) {
            return status(spec, "SKIPPED", withWarning(denied.getMessage(), item.managed().uninstallWarning()));
        } catch (RuntimeException failure) {
            String message = reason(failure);
            return status(spec, "FAILED", withWarning(message, item.managed().uninstallWarning()));
        }
        String warning = item.managed().uninstallWarning();
        if (removed == null || !removed.ok() && removed.exitCode() < 0) {
            return status(spec, "UNKNOWN", withWarning("卸载结果未知，请核对 Helm 发布状态后再操作", warning));
        }
        if (!removed.ok()) {
            return status(spec, "FAILED", withWarning(removed.failureMessage("组件卸载失败"), warning));
        }
        return status(spec, "SUCCESS", withWarning(removed.output(), warning));
    }

    /** 清理已经写入集群。此后撤权或连接变化须记为失败并刷新现场，不能按整批未执行处理。 */
    private void recheckAfterCleanup(String clusterId, long connection) {
        try {
            authorization.checkCurrent(true);
            checkConnection(clusterId, connection);
        } catch (RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "已清理组件配置，权限或连接复核未通过，未启动 Helm，请核对现场", failure);
        }
    }

    /** 已交给 Helm 后发生技术异常时，无法证明发布尚未删除，必须按结果未知处理。 */
    private HelmResult invokeHelm(String kubeconfig, ComponentUninstallTarget target, Duration hookTimeout) {
        try {
            if (hookTimeout.toSeconds() > 0) {
                return helm.uninstall(kubeconfig, target.releaseName(), target.namespace(), hookTimeout);
            }
            return helm.uninstall(kubeconfig, target.releaseName(), target.namespace());
        } catch (CloudPlatformException | ComponentAuthorization.Denied refusal) {
            throw refusal;
        } catch (RuntimeException failure) {
            log.warn("组件卸载未取得 Helm 结果 release={}", target.releaseName(), FailureDiagnostics.diagnostic(failure));
            return new HelmResult(false, -1, null);
        }
    }

    /** 只补未开始的发布，失败项及已完成项不重复记账。 */
    private static ComponentInstallResultDTO stopped(List<ComponentUninstallTarget> targets,
                                                     List<ReleaseStatusDTO> statuses, String message) {
        Set<String> completed = new HashSet<>();
        for (ReleaseStatusDTO release : statuses) {
            completed.add(release.getReleaseName());
        }
        for (ComponentUninstallTarget target : targets) {
            if (!completed.contains(target.releaseName())) {
                statuses.add(status(target.spec(Map.of()), "SKIPPED", message));
            }
        }
        return result(false, message, statuses);
    }

    private static String withWarning(String message, String warning) {
        if (warning == null || warning.isBlank()) {
            return message;
        }
        return message == null || message.isBlank() ? warning : message + "；" + warning;
    }

    /** 技术异常只记录脱敏诊断，业务阻断保留可供管理员处理的条件。 */
    private static String reason(RuntimeException failure) {
        if (failure instanceof ComponentAuthorization.Denied denied) {
            return denied.getMessage();
        }
        log.warn("组件卸载检查或执行未完成", FailureDiagnostics.diagnostic(failure));
        return FailureDiagnostics.businessMessage(failure, "无法核实组件卸载条件，请核对发布和资源状态");
    }
}
