package com.coding.k8sserver.components.install;

import com.coding.common.components.jwt.ComponentAuthorization;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO.ReleaseStatusDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ChartImageOverlay;
import com.coding.k8sserver.components.health.ComponentReadiness;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedRelease;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import com.coding.k8sserver.helm.HelmValuesFile;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.VersionInfo;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/**
 * 按配方顺序在集群执行组件安装。每个 release 开始前复核身份，失败后停止整批。
 * 各组件通过生命周期接口参与执行，凭据、临时文件和各条发布的结果仅属于本次调用。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public final class ComponentReleaseInstaller {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final YAMLMapper YAML = YAMLMapper.builder().build();
    private static final String SUCCESS = "SUCCESS";
    private static final String FAILED = "FAILED";
    private static final String SKIPPED = "SKIPPED";

    private final HelmRunner helm;
    private final ManifestApplier manifests;
    private final ChartBundle charts;
    private final KubernetesClientFactory clientFactory;
    private final ComponentAuthorization authorization;
    /** Spring 按组件编码注入生命周期处理器，未注册的组件沿用原有执行路径。 */
    private final Map<String, ComponentLifecycle> lifecycles;

    /**
     * 一条发布独占的执行资源，按组件分发，不将可变状态保存在单例中。
     *
     * @param spec 本次发布规格
     * @param chartDir 按 Chart 编码和版本选定的本地目录
     * @param valuesFile 成功写出的临时参数文件，由批次循环负责清理
     * @param lifecycle 当前组件的生命周期处理器
     * @param managed 需要独立管理节点和磁盘的发布对象，普通 Chart 为空
     */
    private record PreparedRelease(ReleaseInstallSpecDTO spec, Path chartDir, Path valuesFile,
                                   ComponentLifecycle lifecycle, ManagedRelease managed) {
        @Override
        public String toString() {
            return "PreparedRelease[name=" + spec.getReleaseName() + "]";
        }
    }

    /**
     * 批次预检异常直接向外传播，逐条执行时的失败记录在当前发布明细中。
     *
     * @param request 端点已核对集群访问权限的组件操作及有序发布列表
     * @return 整批结果，权限复核失败时包含尚未执行的发布
     * @throws CloudPlatformException 发布列表为空或批次校验未通过
     */
    public ComponentInstallResultDTO install(ComponentInstallRequestDTO request) {
        List<ReleaseInstallSpecDTO> releases = request.getReleases();
        if (releases == null || releases.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "没有要安装的 release");
        }
        // 按固定 Chart、版本和命名空间核对 Longhorn，阻止其他组件借用卸载操作。
        boolean adminOnly = LonghornLifecycle.matches(request);
        // 所有组件都要检查保留的 GPU 标识，防止更换组件编码绕过专用校验。
        GpuOperatorLifecycle.checkIdentity(request);
        // 只按组件编码分发，历史调用未指定编码时沿用标准流程。
        String code = request.getComponentCode();
        ComponentLifecycle lifecycle = code == null ? ComponentLifecycle.STANDARD
                : lifecycles.getOrDefault(code, ComponentLifecycle.STANDARD);
        // 专用发布不得因处理器装配缺失而退回普通安装，避免跳过实时检查或磁盘验收。
        if (lifecycle == ComponentLifecycle.STANDARD && (adminOnly || "gpu-operator".equals(code))) {
            throw new IllegalStateException("缺少组件安装处理器：" + code);
        }
        // 在获取批次凭据前复核 GPU 实时归属、驱动条件或共享网关的监听冲突。
        lifecycle.preflight(request);
        // 集群校验通过后读取本次批次共用的管理凭据。
        String kubeconfig = clientFactory.adminKubeconfig(request.getClusterId());
        List<ReleaseStatusDTO> statuses = new ArrayList<>();
        LinkedHashSet<String> readinessNotes = new LinkedHashSet<>();

        for (int index = 0; index < releases.size(); index++) {
            ReleaseInstallSpecDTO spec = releases.get(index);
            try {
                // 重复引导也必须先复核权限，Longhorn 额外要求平台管理员角色。
                authorization.checkCurrent(adminOnly);
            } catch (RuntimeException failure) {
                // 撤权时保留已完成的明细，当前及剩余项全部标为未执行。
                return skippedResult(statuses, releases.subList(index, releases.size()), failure);
            }

            // Longhorn 卸载只允许单条发布，无需加载 Chart 或生成 values。
            if (adminOnly && "UNINSTALL".equals(request.getAction())) {
                // 先由专用生命周期确认资源未被占用，再尝试删除固定发布。
                return uninstall(request, spec, kubeconfig, lifecycle);
            }
            Optional<PreparedRelease> prepared;
            try {
                // 先判断是否需要首次引导，再按组件配置和镜像来源准备 Chart 参数。
                prepared = prepareRelease(request, spec, kubeconfig, lifecycle);
            } catch (Exception failure) {
                // 批次和明细共用同一个提示，准备失败后不再下发后续发布。
                String message = failureMessage(failure, "组件安装准备失败，请核对发布历史及配置");
                statuses.add(status(spec, FAILED, message));
                return result(false, message, statuses);
            }
            if (prepared.isEmpty()) {
                // 已成功安装的 OTel 和 Tekton 省略首次引导，不增加 SKIPPED 明细。
                continue;
            }

            PreparedRelease release = prepared.get();
            ReleaseStatusDTO current;
            try {
                // 按发布指定的执行方式二选一。清单模式直接写入资源并等待 CRD，Helm 模式还要完成组件联动。
                current = ReleaseInstallSpecDTO.APPLY_SERVER_SIDE.equals(spec.getApplyMode())
                        ? applyServerSide(request.getClusterId(), kubeconfig, release)
                        : applyHelm(request, kubeconfig, release, readinessNotes);
            } catch (Exception failure) {
                // 将当前发布的异常转换为可写入历史的失败提示，后续按普通失败结束批次。
                current = status(spec, FAILED, failureMessage(failure, "组件安装失败，请核对发布状态"));
            } finally {
                // 单条发布结束立即清理临时参数，清理结果不覆盖安装状态。
                HelmValuesFile.delete(release.valuesFile());
            }
            statuses.add(current);
            if (FAILED.equals(current.getStatus())) {
                // 普通失败不补未执行明细，API 据此区分失败和撤权取消。
                return result(false, current.getMessage(), statuses);
            }
        }
        // 仅在整批成功时汇总就绪提示，按首次出现顺序去重。
        return result(true, readinessNotes.isEmpty() ? null : String.join(" ", readinessNotes), statuses);
    }

    /** 查询权限失败时只对外返回通用提示，正常拒绝则保留授权组件提供的原因。 */
    private static ComponentInstallResultDTO skippedResult(List<ReleaseStatusDTO> completed,
                                                            List<ReleaseInstallSpecDTO> pending,
                                                            RuntimeException failure) {
        String first = pending.getFirst().getReleaseName();
        String reason;
        if (failure instanceof ComponentAuthorization.Denied denied) {
            reason = denied.getMessage();
        } else {
            log.warn("组件操作权限复核失败 release={}", first, FailureDiagnostics.diagnostic(failure));
            reason = "暂时无法核实组件管理权限";
        }
        for (ReleaseInstallSpecDTO spec : pending) {
            // 保留配方顺序和各自的 Chart 版本，不能按同名 release 去重。
            completed.add(status(spec, SKIPPED, reason));
        }
        return result(false, first + " 未执行（" + reason + "），已停止后续操作", completed);
    }

    /** 卸载前仍由 Longhorn 校验资源归属、卸载确认和存储占用。 */
    private ComponentInstallResultDTO uninstall(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO spec,
                                               String kubeconfig, ComponentLifecycle lifecycle) {
        List<ReleaseStatusDTO> statuses = new ArrayList<>();
        try {
            // 构造生命周期时核对现有 release 归属与本次卸载确认。
            ManagedRelease managed = lifecycle.openRelease(request);
            // 批次身份校验已将卸载限制为单条固定发布，存储检查通过后才调用 Helm。
            HelmResult removed = managed.uninstall(
                    () -> helm.uninstall(kubeconfig, LonghornPlan.RELEASE, LonghornPlan.NS));
            // 失败时批次和明细使用同一安全提示，保留原有的成功明细。
            String message = removed.ok() ? removed.output() : removed.failureMessage("组件卸载失败");
            statuses.add(status(spec, removed.ok() ? SUCCESS : FAILED, message));
            return result(removed.ok(), removed.ok() ? null : message, statuses);
        } catch (Exception failure) {
            // 卸载被业务检查拒绝时保留原因，其他异常只在明细和批次中显示通用提示。
            String message = failureMessage(failure, "组件卸载失败，请核对发布状态");
            statuses.add(status(spec, FAILED, message));
            return result(false, message, statuses);
        }
    }

    /** 业务拒绝保留可操作的原因。其他故障仅记录定位信息，不把原异常写进发布历史。 */
    private static String failureMessage(Exception failure, String fallback) {
        log.warn("组件发布失败", FailureDiagnostics.diagnostic(failure));
        return FailureDiagnostics.businessMessage(failure, fallback);
    }

    /** 已有成功版本时仅跳过首条引导，避免重放时删除已有采集器或 TektonConfig。 */
    private Optional<PreparedRelease> prepareRelease(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO spec,
                                                     String kubeconfig, ComponentLifecycle lifecycle)
            throws IOException {
        // 先核对首尾发布是否构成两阶段引导，再查询该 release 的成功历史。
        if (lifecycle.isBootstrap(request, spec)
                && helm.hasSuccessfulRevision(kubeconfig, spec.getReleaseName(), spec.getNamespace())) {
            return Optional.empty();
        }
        // Longhorn 在渲染前核对节点和磁盘，使用验收过的计划生成 Chart 参数。
        ManagedRelease managed = lifecycle.openRelease(request);
        // 根据本次发布指定的 Chart 和版本读取离线目录，禁止用最新版本代替。
        Path chartDir = charts.chartDir(spec.getChartCode(), spec.getChartVersion());
        // 受管发布使用刚完成预检的参数，普通发布沿用 API 下发的值。
        Map<String, Object> values = managed == null ? spec.getValues() : managed.values();
        if (!isBlank(spec.getImageRegistryHost())) {
            // 只覆盖 Chart 默认值中需要改写的镜像，保留平台已指定的参数。
            values = ChartImageOverlay.forRelease(chartDir, spec.getChartCode(), values,
                    spec.getImageRegistryHost(), spec.getImageRegistryProject());
        }
        // 成功返回的临时文件由批次循环在本条发布结束时清理。
        Path valuesFile = writeValues(values);
        return Optional.of(new PreparedRelease(spec, chartDir, valuesFile, lifecycle, managed));
    }

    /** 超大 Chart 不建立 Helm release，完整写入后先等 CRD 就绪，后续发布才能创建对应资源。 */
    private ReleaseStatusDTO applyServerSide(String clusterId, String kubeconfig, PreparedRelease release) {
        ReleaseInstallSpecDTO spec = release.spec();
        KubernetesClient client = clientFactory.getAdminClient(clusterId);
        // 用集群实际支持的版本渲染未截断清单，避免选中集群不再提供的准入策略 API。
        HelmResult rendered = helm.renderFull(kubeconfig, release.chartDir(), release.valuesFile(), spec.getNamespace(),
                kubeVersion(client), admissionPolicyApiVersions(client));
        if (!rendered.ok()) {
            return status(spec, FAILED, rendered.failureMessage("预检失败"));
        }
        // 清单未显式指定命名空间的对象落入当前 release 的命名空间。
        HelmResult applied = manifests.applyServerSide(kubeconfig, rendered.output(), spec.getNamespace());
        if (!applied.ok()) {
            return status(spec, FAILED, "组件清单写入失败，请核对集群资源状态");
        }
        // 对已写入的 CRD 去重并等待 Established，普通对象无需这一步。
        List<String> crds = crdNames(rendered.output());
        // 没有自定义资源定义时跳过等待，否则必须确认全部可用才能继续。
        HelmResult waited = crds.isEmpty() ? null : manifests.waitCrdsEstablished(kubeconfig, crds);
        if (waited != null && !waited.ok()) {
            return status(spec, FAILED, "CRD 已写入，但未确认 Established，请核对 CRD 状态");
        }
        return status(spec, SUCCESS, "已用 server-side apply 落盘（不建 Helm release）");
    }

    /** 保留 Helm 预检、安装、就绪和联动的执行顺序，成功后的联动异常仍使当前项失败。 */
    private ReleaseStatusDTO applyHelm(ComponentInstallRequestDTO request, String kubeconfig, PreparedRelease release,
                                       Set<String> readinessNotes) throws IOException {
        ReleaseInstallSpecDTO spec = release.spec();
        String clusterId = request.getClusterId();
        String name = spec.getReleaseName();
        String namespace = spec.getNamespace();
        Path chartDir = release.chartDir();
        Path valuesFile = release.valuesFile();
        // 编辑和升级按已有 release 渲染，模板预检失败时不触碰集群。
        boolean upgrade = "UPGRADE".equals(request.getAction()) || "EDIT".equals(request.getAction());
        HelmResult rendered = helm.renderComponent(kubeconfig, chartDir, valuesFile, name, namespace, upgrade);
        if (!rendered.ok()) {
            return status(spec, FAILED, rendered.failureMessage("预检失败"));
        }
        // CRD 场景可能产生误报，普通服务端预检失败只记警告。Longhorn 必须通过才能安装。
        HelmResult dry = helm.dryRunServer(kubeconfig, chartDir, valuesFile, name, namespace);
        if (release.managed() != null) {
            // 受管的 Longhorn 发布不允许带着服务端预检错误继续写入。
            release.managed().checkDryRun(dry);
        }
        String message = dry.ok() ? null : dry.failureMessage("服务端预检警告（不阻断）");
        // Calico 只在安装前核对版本与归属，将实际写入延迟到 Helm 成功之后。
        Runnable onSuccess = release.lifecycle().beforeInstall(request, spec, chartDir);
        // 仅为有离线节点的 DaemonSet 准备定制等待策略。Longhorn 使用自身的严格验收。
        ComponentReadiness wait = release.managed() == null
                ? ComponentReadiness.prepare(clientFactory.getAdminClient(clusterId), namespace, rendered.output())
                : null;
        // 将实际 Helm 调用延迟到节点标记准备完成，普通安装沿用默认等待或离线节点策略。
        Supplier<HelmResult> install = () -> wait == null
                ? helm.apply(kubeconfig, chartDir, valuesFile, name, namespace, labels(request))
                : helm.applyComponent(kubeconfig, chartDir, valuesFile, name, namespace, labels(request), wait);
        // Longhorn 在 Helm 调用前后执行节点标记维护、失败补偿和存储验收。
        HelmResult applied = release.managed() == null ? install.get() : release.managed().install(install);
        if (!applied.ok()) {
            return status(spec, FAILED, applied.failureMessage("组件安装失败"));
        }
        if (wait != null && !isBlank(applied.output())) {
            // 批次只汇总就绪提示，单项明细还要保留服务端预检警告。
            readinessNotes.add(applied.output());
            message = isBlank(message) ? applied.output() : applied.output() + " " + message;
        }
        // 先写入按当前版本核对过的变更，再执行主 Chart 的监控联动。
        onSuccess.run();
        // 组件自行判定是否需要联动，失败时沿用当前项失败并停止后续发布的处理。
        String note = release.lifecycle().afterInstall(clusterId, spec);
        if (note != null) {
            message = message == null ? note : message + "；" + note;
        }
        return status(spec, SUCCESS, message);
    }

    /** 相同 release 名可在配方中出现多次，每次独立回报当前版本及结果。 */
    private static ReleaseStatusDTO status(ReleaseInstallSpecDTO spec, String state, String message) {
        ReleaseStatusDTO status = new ReleaseStatusDTO();
        status.setReleaseName(spec.getReleaseName());
        status.setChartVersion(spec.getChartVersion());
        status.setStatus(state);
        status.setMessage(message);
        return status;
    }

    private static ComponentInstallResultDTO result(boolean success, String message, List<ReleaseStatusDTO> statuses) {
        ComponentInstallResultDTO out = new ComponentInstallResultDTO();
        out.setSuccess(success);
        out.setMessage(message);
        out.setReleases(statuses);
        return out;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 集群的 {@code major.minor}（minor 可能带 "+"）：渲染要按它算 capabilities */
    private static String kubeVersion(KubernetesClient client) {
        VersionInfo version = client.getKubernetesVersion();
        String minor = version.getMinor() == null ? "" : version.getMinor().replaceAll("\\D", "");
        return version.getMajor() + "." + minor;
    }

    /**
     * 只传递集群实际提供的准入策略版本。若按 Helm 自带的版本选择 MutatingAdmissionPolicy，
     * 可能渲染出目标集群已不提供的 v1beta1，导致写入失败。
     */
    private static List<String> admissionPolicyApiVersions(KubernetesClient client) {
        List<String> out = new ArrayList<>();
        for (String version : List.of("v1", "v1beta1", "v1alpha1")) {
            String groupVersion = "admissionregistration.k8s.io/" + version;
            // 各版本独立探测，缺失一个版本不能阻断对其余版本的判断。
            if (servesAdmissionPolicy(client, groupVersion)) {
                out.add(groupVersion + "/MutatingAdmissionPolicy");
            }
        }
        return out;
    }

    /** 只向 Helm 声明集群实际提供的准入策略 API，探测失败时跳过当前版本。 */
    private static boolean servesAdmissionPolicy(KubernetesClient client, String groupVersion) {
        try {
            APIResourceList resources = client.getApiResources(groupVersion);
            return resources != null && resources.getResources() != null
                    && resources.getResources().stream().anyMatch(r -> "mutatingadmissionpolicies".equals(r.getName()));
        } catch (RuntimeException unavailable) {
            // 探测失败时不把该版本传给 Helm，继续尝试其余版本。
            log.debug("无法探测准入策略版本 {}，异常类型 {}", groupVersion, unavailable.getClass().getSimpleName());
            return false;
        }
    }

    /** 从完整清单按出现顺序提取不重复的 CRD 名称，无法解析的单条文档不影响其余资源。 */
    private static List<String> crdNames(String manifest) {
        List<String> names = new ArrayList<>();
        if (isBlank(manifest)) {
            return names;
        }
        for (String doc : manifest.split("(?m)^---[ \t]*$")) {
            // 只等待具备名称的 CustomResourceDefinition，其他种类的资源不参与等待。
            String name = crdName(doc);
            if (!isBlank(name) && !names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /** 只从 CRD 文档读取名称，普通资源、空文档和不可解析的片段不参与等待。 */
    private static String crdName(String doc) {
        if (doc.isBlank()) {
            return null;
        }
        try {
            JsonNode root = YAML.readTree(doc);
            if (root == null || !"CustomResourceDefinition".equals(root.path("kind").asString(""))) {
                return null;
            }
            return root.path("metadata").path("name").asString("");
        } catch (RuntimeException invalid) {
            // 清单可能含 Secret，不输出解析异常中的原文。
            log.debug("忽略无法识别 CRD 名称的文档，异常类型 {}", invalid.getClass().getSimpleName());
            return null;
        }
    }

    /** Helm release 的归属标签供后续安装和卸载核对。 */
    private static Map<String, String> labels(ComponentInstallRequestDTO request) {
        Map<String, String> labels = new LinkedHashMap<>();
        labels.put("platform.coding/managed", "true");
        labels.put("platform.coding/component", request.getComponentCode());
        labels.put("platform.coding/cluster", request.getClusterId());
        return labels;
    }

    /** JSON 是合法的 YAML 子集，空参数仍写入一个空对象。 */
    private static Path writeValues(Map<String, Object> values) throws IOException {
        return HelmValuesFile.write("values-", JSON.writeValueAsString(values == null ? Map.of() : values));
    }
}
