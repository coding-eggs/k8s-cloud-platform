package com.coding.k8sserver.components.install;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedRelease;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedUninstall;
import com.coding.k8sserver.helm.HelmResult;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PersistentVolume;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.batch.v1.Job;
import io.fabric8.kubernetes.api.model.batch.v1.JobStatus;
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.api.model.storage.VolumeAttachment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.V1StorageAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.coding.common.models.k8s.dto.LonghornPlan.LABEL;
import static com.coding.common.models.k8s.dto.LonghornPlan.NS;
import static com.coding.common.models.k8s.dto.LonghornPlan.reject;

/**
 * 单次 Longhorn 发布的资源归属、节点标记、磁盘验收与卸载保护。
 * Helm 负责 CRD、工作负载和卸载钩子，平台只维护自己的节点标记。
 */
@Slf4j
final class LonghornManagedRelease implements ManagedRelease, ManagedUninstall {
    private static final ComponentReleaseGuard RELEASE_GUARD =
            new ComponentReleaseGuard("longhorn", "Longhorn", LonghornPlan.UNINSTALL_TARGET);
    private static final String CREATE = "node.longhorn.io/create-default-disk";
    private static final String DRIVER = "driver.longhorn.io";
    private static final String FLAG = "deleting-confirmation-flag";
    private static final String UNINSTALL_JOB = "longhorn-uninstall";
    private static final String FLAG_WARNING = "未能确认 Longhorn 删除确认开关已恢复，请核查 deleting-confirmation-flag";
    private static final String HOOK_WARNING = "请核查 longhorn-uninstall 任务和 deleting-confirmation-flag，勿直接重复卸载";
    private static final String NODE_WARNING = "Longhorn 已卸载，节点标记可能未清理完整，请核查平台添加的标签和注解";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KubernetesClient client;
    private final String cluster;
    private final ComponentAction action;
    private final LonghornPlan plan;
    private final String releaseRevision;
    private String flagRevision;
    private String uninstallWarning;

    /**
     * 从安装请求提取集群、操作和存储参数，供后续生命周期操作共用。
     *
     * @param client 访问目标集群的客户端
     * @param request 经完整批次校验的 Longhorn 单条发布请求
     */
    LonghornManagedRelease(KubernetesClient client, ComponentInstallRequestDTO request) {
        this.client = client;
        cluster = request.getClusterId();
        action = request.actionType();
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        Map<String, Object> values = spec.getValues();
        // 无论安装或卸载，先排除外部 release 和不允许接管的资源。
        releaseRevision = checkOwnership();
        if (action == ComponentAction.UNINSTALL) {
            // 只读预检无需用户输入。执行时由公共卸载入口核对确认名和整批资源版本。
            plan = null;
            return;
        }
        // 安装和升级只接受 API 根据磁盘计划生成的 platformLonghorn 参数。
        plan = values == null ? null : JSON.convertValue(values.get("platformLonghorn"), LonghornPlan.class);
        if (plan == null) {
            reject("缺少 Longhorn 磁盘配置");
        }
        // 先检查计划本身，再检查集群里已经配置的节点标签和挂载点。
        plan.validate();
        for (Node node : client.nodes().list().getItems()) {
            // 已管理的节点必须保留原来的挂载点，其他节点不能带有冲突标记。
            checkNode(node);
        }
        // 节点与数据盘必须通过目标集群里的临时 Pod 检查，失败时不执行 Helm。
        LonghornPlan.Report report =
                LonghornPreflight.inspect(client, plan, spec.getImageRegistryHost(), spec.getImageRegistryProject(),
                        releaseRevision != null);
        // 按预检报告的节点顺序汇总失败项，一次返回所有未通过的原因。
        String problems = report.results().stream().filter(r -> !r.passed()).map(r -> r.node() + "：" + r.message())
                .collect(Collectors.joining("；"));
        if (!problems.isEmpty()) {
            reject(problems);
        }
    }

    /** 升级需要保留原有节点和挂载点，外部系统管理的标记不可接管。 */
    private void checkNode(Node node) {
        Map<String, String> labels = node.getMetadata().getLabels();
        String name = node.getMetadata().getName();
        if (owned(node)) {
            if (!plan.nodes().contains(name)) {
                reject("请保留已有 Longhorn 节点 " + name);
            }
            if (!plan.diskPath().equals(node.getMetadata().getAnnotations().get(LABEL))) {
                reject(name + " 的 Longhorn 挂载点与安装记录不符");
            }
        } else if (labels.containsKey(CREATE) || labels.containsKey(LABEL)
                || node.getMetadata().getAnnotations().containsKey(LABEL)) {
            reject(name + " 已有外部 Longhorn 节点配置，平台不会覆盖");
        }
    }

    @Override
    public Map<String, Object> values() {
        return plan.values();
    }

    @Override
    public void checkDryRun(HelmResult dryRun) {
        if (!dryRun.ok()) {
            reject("Longhorn 服务端预检失败，请核对安装参数和集群准入策略");
        }
    }

    /** 安装、升级、卸载都以目标集群里的发布为准。首次安装额外排除同名存储类和残留 CRD。 */
    private String checkOwnership() {
        // 发布记录和管理工作负载必须属于同一集群，卸载时还需绑定管理工作负载的版本。
        String revision = managedRevision(client, cluster, action == ComponentAction.UNINSTALL);
        if (revision == null && (action != ComponentAction.INSTALL
                || client.storage().v1().storageClasses().withName("longhorn").get() != null
                || client.apiextensions().v1().customResourceDefinitions()
                        .withName("volumes.longhorn.io").get() != null)) {
            reject("存在外部安装或残留的 Longhorn 资源，或找不到平台 release，已停止操作");
        }
        // 等待旧卸载钩子确实停止，避免 Helm 创建同名 Job 前先删除仍在工作的旧任务。
        if (!hookStopped()) {
            reject("Longhorn 卸载任务 longhorn-uninstall 尚未结束，请先核查任务状态");
        }
        if (action == ComponentAction.UNINSTALL) {
            return revision;
        }
        // 安装和升级需要特权工作负载，卸载无需再检查该准入标签。
        Namespace ns = client.namespaces().withName(NS).get();
        if (ns != null && !"privileged".equals(ns.getMetadata().getLabels()
                .getOrDefault("pod-security.kubernetes.io/enforce", "privileged"))) {
            reject("longhorn-system 的 Pod 安全策略禁止特权组件");
        }
        return revision;
    }

    /** 单独预检和实际发布共用归属判断。无发布且无管理工作负载时返回 null，不能据旧标签复用磁盘。 */
    static String managedRevision(KubernetesClient client, String cluster, boolean uninstall) {
        // 所有历史版本都要核对，不能靠某一条合法记录掩盖同名的外部发布。
        List<Secret> secrets = RELEASE_GUARD.history(client);
        // 发布记录可能已被移除，仍在运行的管理工作负载必须单独确认归属。
        DaemonSet manager = client.apps().daemonSets().inNamespace(NS).withName("longhorn-manager").get();
        if (manager != null && (secrets.isEmpty() || !managerBelongsToRelease(manager.getMetadata()))) {
            reject("longhorn-manager 不属于平台 release");
        }
        if (secrets.isEmpty()) {
            return null;
        }
        long latest = 0;
        String state = null;
        for (Secret secret : secrets) {
            // Secret 列表不保证修订顺序，按 Helm 修订号识别最后一次操作。
            long number = RELEASE_GUARD.revision(secret, cluster, uninstall);
            if (number > latest) {
                latest = number;
                state = secret.getMetadata().getLabels().get("status");
            }
        }
        // 保留历史卸载的旧版本不能证明磁盘仍在使用。管理组件尚未清理时也不能接管。
        if ("uninstalling".equals(state) || "uninstalled".equals(state) && manager != null) {
            reject("Longhorn 发布仍在卸载或存在残留管理组件，请先核查 Helm 发布");
        }
        if ("uninstalled".equals(state)) {
            return null;
        }
        // 发布历史按版本身份排序。卸载还要识别管理工作负载的替换和原地更新。
        List<String> versions = secrets.stream().map(s -> RELEASE_GUARD.versionOf(s.getMetadata())).sorted().toList();
        String workload = uninstall && manager != null ? RELEASE_GUARD.versionOf(manager.getMetadata()) : "";
        // 使用版本摘要比对现场变化，不将 Secret 内容或集群对象传出执行面。
        return ComponentUninstallCheck.digest(JSON.writeValueAsString(List.of(versions, workload)));
    }

    /** DaemonSet 可以尚未创建，但已存在时其 Helm 管理者、发布名和命名空间必须一致。 */
    private static boolean managerBelongsToRelease(ObjectMeta meta) {
        return meta != null && NS.equals(meta.getNamespace()) && "longhorn-manager".equals(meta.getName())
                && RELEASE_GUARD.owns(meta);
    }

    /** 仅同时具备平台标签、自动建盘标签和挂载点注解的节点可由平台清理。 */
    private static boolean owned(Node node) {
        ObjectMeta meta = node.getMetadata();
        return "true".equals(meta.getLabels().get(LABEL)) && "true".equals(meta.getLabels().get(CREATE))
                && !meta.getAnnotations().getOrDefault(LABEL, "").isBlank();
    }

    /** 已管理的节点还要在 Longhorn 节点配置中找到同一挂载点，新增磁盘不能跳过空盘检查。 */
    static boolean hasDisk(KubernetesClient client, Node node, String path) {
        ObjectMeta meta = node.getMetadata();
        if (!owned(node) || !path.equals(meta.getAnnotations().get(LABEL))) {
            return false;
        }
        // 只核对配置路径。已存在但尚未就绪的盘仍可重试安装，就绪与调度状态在 Helm 完成后验收。
        GenericKubernetesResource storage = client.genericKubernetesResources(crd("nodes"))
                .inNamespace(NS).withName(meta.getName()).get();
        return storage != null && storage.get("spec", "disks") instanceof Map<?, ?> disks
                && disks.values().stream().anyMatch(disk -> disk instanceof Map<?, ?> spec
                        && path.equals(spec.get("path")));
    }

    /**
     * 保存本次写入或卸载前看到的节点身份。心跳会改变资源版本，清理时再锁定最新读取的版本。
     *
     * @param name Kubernetes 节点名
     * @param uid 该节点的对象身份，防止同名重建后误删标记
     * @param path 读取标记时记录的 Longhorn 挂载点，标记不完整时为空且不可清理
     */
    private record NodeMark(String name, String uid, String path) {
        static NodeMark of(Node node) {
            ObjectMeta meta = node.getMetadata();
            return new NodeMark(meta.getName(), meta.getUid(), owned(node) ? meta.getAnnotations().get(LABEL) : null);
        }
    }

    /** 只在 Helm 开始前失败或尚未留下发布记录时清理本次新增的标记。 */
    @Override
    public HelmResult install(Supplier<HelmResult> helm) {
        // 渲染及服务端预检期间发布可能被删除或替换，不能沿用旧发布的磁盘复用结论。
        if (!Objects.equals(releaseRevision, checkOwnership())) {
            reject("Longhorn 发布已变化，请重新检查磁盘");
        }
        List<NodeMark> added = new ArrayList<>();
        boolean started = false;
        boolean applied = false;
        try {
            // 在每次写入完成后再登记补偿对象，保留原本已由平台管理的节点。
            markNodes(added);
            started = true;
            // 标记完成后才允许 Helm 开始写入，执行结果决定是否验收或补偿。
            HelmResult result = helm.get();
            applied = result.ok();
            if (applied) {
                // 仅 Helm 成功后核对存储类、磁盘调度与 CSI 驱动。
                verifyDisks();
            }
            return result;
        } finally {
            // 发布记录可能已落地，查不清时保留标记。补偿失败不能覆盖 Helm 结果或原始异常。
            if (!applied && !added.isEmpty() && (!started || noReleaseAfterFailure())) {
                added.forEach(this::clearMark);
            }
        }
    }

    /** 无法确认 Helm 是否写入资源时保留节点标记，以免中断已启动的 CSI。 */
    private boolean noReleaseAfterFailure() {
        try {
            return RELEASE_GUARD.history(client).isEmpty();
        } catch (RuntimeException failure) {
            log.warn("Longhorn 安装失败后无法核对发布，保留节点标记 cluster={}", cluster,
                    FailureDiagnostics.diagnostic(failure));
            return false;
        }
    }

    /** 按快照逐个清理，失败只返回核查提示，不中断后续节点或覆盖原始结果。 */
    private boolean clearMark(NodeMark mark) {
        if (mark.uid() == null || mark.uid().isBlank() || mark.path() == null) {
            log.warn("Longhorn 节点身份或标记不完整，跳过清理 cluster={} node={}", cluster, mark.name());
            return false;
        }
        try {
            // 节点已消失时无需清理。同名重建、挂载点改变或标记不再完整时保留现场。
            Node current = client.nodes().withName(mark.name()).get();
            if (current == null) {
                return true;
            }
            ObjectMeta meta = current.getMetadata();
            if (!mark.equals(NodeMark.of(current)) || meta.getDeletionTimestamp() != null
                    || meta.getResourceVersion() == null || meta.getResourceVersion().isBlank()) {
                log.warn("Longhorn 节点身份或标记已变化，跳过清理 cluster={} node={}", cluster, mark.name());
                return false;
            }
            // 只移除本次核实的三个标记，提交时携带重读的资源版本，保留其他标签和注解。
            client.nodes().resource(current).edit(n -> {
                n.getMetadata().getLabels().remove(LABEL);
                n.getMetadata().getLabels().remove(CREATE);
                n.getMetadata().getAnnotations().remove(LABEL);
                return n;
            });
            return true;
        } catch (RuntimeException failure) {
            log.warn("Longhorn 清理节点标记失败 cluster={} node={}", cluster, mark.name(),
                    FailureDiagnostics.diagnostic(failure));
            return false;
        }
    }

    /** 跳过已有标记的节点，仅用更新回执登记本次新增的标记。 */
    private void markNodes(List<NodeMark> added) {
        for (String name : plan.nodes()) {
            Resource<Node> resource = client.nodes().withName(name);
            Node current = resource.get();
            if (owned(current)) {
                // 不接管预检后已被改到其他挂载点的节点。
                checkNode(current);
                continue;
            }
            // 编辑回调按最新资源再核对一次标记，防止覆盖并发更新。
            Node marked = resource.edit(n -> markNode(n, name));
            // 只补偿实际写入成功的节点，记录服务端返回的 UID 和挂载点。
            added.add(NodeMark.of(marked));
        }
    }

    /** 拒绝覆盖预检后出现的标签或注解，并在同一次更新中记录挂载点。 */
    private Node markNode(Node n, String name) {
        ObjectMeta meta = n.getMetadata();
        if (meta.getLabels().containsKey(LABEL) || meta.getLabels().containsKey(CREATE)
                || meta.getAnnotations().containsKey(LABEL)) {
            reject(name + " 的节点标记已变化，请重新检查");
        }
        meta.getLabels().put(LABEL, "true");
        meta.getLabels().put(CREATE, "true");
        meta.getAnnotations().put(LABEL, plan.diskPath());
        return n;
    }

    /** 节点、卷和设置均按 Longhorn 的命名空间级资源访问。 */
    private static ResourceDefinitionContext crd(String plural) {
        return new ResourceDefinitionContext.Builder().withGroup("longhorn.io").withVersion("v1beta2")
                .withNamespaced(true).withPlural(plural).build();
    }

    /** 同一块磁盘必须路径匹配、允许调度，且状态中已报告 Ready。 */
    static boolean ready(GenericKubernetesResource node, String path) {
        if (node == null || !(node.get("spec", "disks") instanceof Map<?, ?> disks)
                || !(node.get("status", "diskStatus") instanceof Map<?, ?> status)) {
            return false;
        }
        for (Map.Entry<?, ?> entry : disks.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> spec && path.equals(spec.get("path"))
                    && Boolean.TRUE.equals(spec.get("allowScheduling"))
                    && status.get(entry.getKey()) instanceof Map<?, ?> state
                    && state.get("conditions") instanceof List<?> conditions
                    && conditions.stream().anyMatch(c -> c instanceof Map<?, ?> condition
                    && "Ready".equals(condition.get("type")) && "True".equals(condition.get("status")))) {
                return true;
            }
        }
        return false;
    }

    /** 按安装计划等待存储类、数据盘和 CSI 节点驱动全部可用。 */
    private void verifyDisks() {
        V1StorageAPIGroupDSL storage = client.storage().v1();
        // 先等 CSI 提供者正确注册，随后核对存储类的不可变配置。
        storage.storageClasses().withName("longhorn").waitUntilCondition(
                sc -> sc != null && DRIVER.equals(sc.getProvisioner()), 90, TimeUnit.SECONDS);
        StorageClass sc = storage.storageClasses().withName("longhorn").get();
        // 核对已有存储类的回收策略、扩容开关和副本数，名称相同并不保证配置兼容。
        if (!"Retain".equals(sc.getReclaimPolicy()) || !"true".equals(String.valueOf(sc.getAllowVolumeExpansion()))
                || !Integer.toString(plan.replicas()).equals(sc.getParameters().get("numberOfReplicas"))
                || "true".equals(sc.getMetadata().getAnnotations()
                        .get("storageclass.kubernetes.io/is-default-class"))) {
            reject("Longhorn 存储类与平台配置不符，请检查副本数、回收策略、扩容及默认存储类设置");
        }
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> nodes =
                client.genericKubernetesResources(crd("nodes")).inNamespace(NS);
        for (String name : plan.nodes()) {
            try {
                // 核对计划指定的实际挂载点，其他磁盘就绪不能代替目标磁盘。
                nodes.withName(name).waitUntilCondition(n -> ready(n, plan.diskPath()), 90, TimeUnit.SECONDS);
                // 磁盘可调度后，再等待同一节点注册 Longhorn CSI 驱动。
                storage.csiNodes().withName(name).waitUntilCondition(n -> n != null && n.getSpec().getDrivers().stream()
                        .anyMatch(driver -> DRIVER.equals(driver.getName())), 90, TimeUnit.SECONDS);
            } catch (RuntimeException e) {
                throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                        "Helm 已执行，但 " + name + " 的 Longhorn 数据盘或 CSI 未就绪，请检查磁盘挂载及驱动状态", e);
            }
        }
    }

    /** 在继续操作前核对是否仍有存储资源。 */
    private void requireEmpty() {
        Set<String> classes = new HashSet<>();
        Set<String> otherClasses = new HashSet<>();
        classes.add("longhorn");
        // 自定义存储类按实际提供者归类。已知其他驱动的 PVC 可用来核对尚未选定快照类的请求。
        for (StorageClass type : RELEASE_GUARD.complete(client.storage().v1().storageClasses().list())) {
            if (DRIVER.equals(type.getProvisioner())) {
                classes.add(type.getMetadata().getName());
            } else if (type.getProvisioner() != null && !type.getProvisioner().isBlank()) {
                otherClasses.add(type.getMetadata().getName());
            }
        }
        Set<String> otherClaims = new HashSet<>();
        // PVC 名称只在命名空间内唯一，其他租户的同名卷不能作为来源凭证。
        List<PersistentVolumeClaim> claims =
                RELEASE_GUARD.complete(client.persistentVolumeClaims().inAnyNamespace().list());
        for (PersistentVolumeClaim pvc : claims) {
            String name = pvc.getMetadata().getNamespace() + "/" + pvc.getMetadata().getName();
            String type = pvc.getSpec().getStorageClassName();
            if (classes.contains(type)) {
                reject("仍有 PVC 使用 Longhorn：" + name);
            }
            if (otherClasses.contains(type)) {
                otherClaims.add(name);
            }
        }
        // PVC 已删除的保留卷仍可能占用存储，同时按存储类和 CSI 驱动核对。
        for (PersistentVolume pv : RELEASE_GUARD.complete(client.persistentVolumes().list())) {
            if (classes.contains(pv.getSpec().getStorageClassName())
                    || (pv.getSpec().getCsi() != null && DRIVER.equals(pv.getSpec().getCsi().getDriver()))) {
                reject("仍有 Longhorn PV（含保留卷）：" + pv.getMetadata().getName());
            }
        }
        // 即使卷已删除，也不能在挂载记录仍存在时卸载驱动。
        for (VolumeAttachment va : RELEASE_GUARD.complete(client.storage().v1().volumeAttachments().list())) {
            if (DRIVER.equals(va.getSpec().getAttacher())) {
                reject("仍有 Longhorn 挂载：" + va.getMetadata().getName());
            }
        }
        // 同时检查已生成的快照内容和仍在等待驱动处理的快照。
        requireNoSnapshots(otherClaims);
        // 卷或基础镜像消失后仍可能残留引擎、共享管理器或镜像数据源，不拦截常驻的节点和实例管理资源。
        for (String plural : List.of("volumes", "replicas", "volumeattachments", "snapshots", "backups",
                "backupvolumes", "backingimages", "backupbackingimages", "systembackups", "systemrestores",
                "orphans", "engines", "sharemanagers", "backingimagedatasources")) {
            List<GenericKubernetesResource> items =
                    RELEASE_GUARD.complete(client.genericKubernetesResources(crd(plural)).inAnyNamespace().list());
            if (!items.isEmpty()) {
                reject("请先处理 Longhorn " + plural + "：" + items.getFirst().getMetadata().getName());
            }
        }
    }

    /** 区分集群级快照内容和各命名空间的快照。未绑定的快照仍可能在等待 Longhorn 处理。 */
    private void requireNoSnapshots(Set<String> otherClaims) {
        Set<String> otherContents = new HashSet<>();
        // 内容已由驱动接管时以实际驱动为准，保留其他驱动的内容名供无快照类的预置快照核对。
        for (GenericKubernetesResource content : snapshots("volumesnapshotcontents", false)) {
            String name = content.getMetadata().getName();
            Object driver = content.get("spec", "driver");
            if (DRIVER.equals(driver) || !(driver instanceof String value) || value.isBlank()) {
                reject("仍有 Longhorn 卷快照内容或无法核实驱动：" + name);
            }
            otherContents.add(name);
        }
        // 没有快照对象就无需读取快照类，兼容未安装快照 API 的集群。
        List<GenericKubernetesResource> snapshots = snapshots("volumesnapshots", true);
        if (snapshots.isEmpty()) {
            return;
        }
        Map<String, String> drivers = new HashMap<>();
        for (GenericKubernetesResource type : snapshots("volumesnapshotclasses", false)) {
            if (type.get("driver") instanceof String driver && !driver.isBlank()) {
                drivers.put(type.getMetadata().getName(), driver);
            }
        }
        for (GenericKubernetesResource snapshot : snapshots) {
            // 未生成内容时按快照类判断，已明确归属其他 CSI 驱动的快照不阻断卸载。
            String namespace = snapshot.getMetadata().getNamespace();
            Object className = snapshot.get("spec", "volumeSnapshotClassName");
            String driver = drivers.get(className);
            String name = namespace + "/" + snapshot.getMetadata().getName();
            if (DRIVER.equals(driver)) {
                reject("仍有 Longhorn 卷快照：" + name);
            }
            // 动态快照可以暂时没有快照类，只认可同一命名空间内且存储驱动已知的源 PVC。
            if (className == null && snapshot.get("spec", "source", "persistentVolumeClaimName") instanceof String claim
                    && otherClaims.contains(namespace + "/" + claim)) {
                continue;
            }
            if (driver == null && !otherContents.contains(snapshot.get("status", "boundVolumeSnapshotContentName"))
                    && !otherContents.contains(snapshot.get("spec", "source", "volumeSnapshotContentName"))) {
                reject("无法核实卷快照的存储驱动，请先检查：" + name);
            }
        }
    }

    /** 只有对应 CRD 确实不存在时才跳过。读取被拒或分页不完整不能视作没有快照。 */
    private List<GenericKubernetesResource> snapshots(String plural, boolean namespaced) {
        String group = "snapshot.storage.k8s.io";
        if (client.apiextensions().v1().customResourceDefinitions().withName(plural + "." + group).get() == null) {
            return List.of();
        }
        ResourceDefinitionContext type = new ResourceDefinitionContext.Builder().withGroup(group)
                .withVersion("v1").withNamespaced(namespaced).withPlural(plural).build();
        // VolumeSnapshot 分布在各个业务命名空间，内容和快照类是集群级资源。
        return namespaced ? RELEASE_GUARD.complete(client.genericKubernetesResources(type).inAnyNamespace().list())
                : RELEASE_GUARD.complete(client.genericKubernetesResources(type).list());
    }

    /** 预检只读。开关的身份、版本和值都参与确认，缺失或异常值不能按关闭处理。 */
    @Override
    public String revision() {
        // 预检发现业务占用时直接阻断，不生成可供提交的版本。
        requireEmpty();
        // 读取目标开关，使用 UID、资源版本及实际取值生成确认依据。
        flagRevision = flagVersion(client.genericKubernetesResources(crd("settings"))
                .inNamespace(NS).withName(FLAG).get());
        // 发布或开关任一变化都会使此前确认失效。
        return ComponentUninstallCheck.digest(releaseRevision + flagRevision);
    }

    /** 当前 Chart 的 pre-delete Job 最多执行 900 秒，给控制器上报终态预留一分钟。 */
    @Override
    public Duration hookTimeout() {
        return Duration.ofMinutes(16);
    }

    /** 两次核查占用和资源归属，只有能够确定卸载未完成时才尝试补偿本次开关。 */
    @Override
    public HelmResult uninstall(Supplier<HelmResult> helm) {
        uninstallWarning = null;
        // 确认至执行之间可能出现新占用，先复查再操作开关。
        requireEmpty();
        // 固定本次可清理的节点。无法列举时仍允许卸载，成功后提示人工核查。
        List<NodeMark> marks = nodeMarks();
        // 开关限定在当前发布的固定命名空间，复核与回退使用同一目标。
        Resource<GenericKubernetesResource> setting =
                client.genericKubernetesResources(crd("settings")).inNamespace(NS).withName(FLAG);
        GenericKubernetesResource flag = setting.get();
        // 只接受与预检完全相同的发布和设置，拒绝接管同名重建的资源。
        if (!flagVersion(flag).equals(flagRevision) || !releaseRevision.equals(checkOwnership())) {
            reject("Longhorn 发布或删除确认设置已变化，请重新预检");
        }
        boolean restore = "false".equals(flag.get("value"));
        // 管理员原本打开的开关不归本次补偿。新打开时以服务端回执为准，不能猜测下一版本。
        String opened = restore ? openFlag(flag) : flagRevision;
        try {
            // 开关写入期间新增的卷、挂载和快照仍须阻断卸载。
            requireEmpty();
            // 交给 Helm 前重新核对发布版本、旧钩子终态和开关写入回执。
            if (!releaseRevision.equals(checkOwnership()) || !opened.equals(flagVersion(setting.get()))) {
                reject("Longhorn 发布或删除确认设置已变化，请重新预检");
            }
            // 公共入口在此回调内再次复核权限和集群连接，再启动实际的 Helm 命令。
            HelmResult result = helm.get();
            if (result != null && result.ok()) {
                restore = false;
                // 成功后的清理问题只作提示，不能触发再次卸载。
                clearOwnedNodes(marks);
            } else if (uncertainOutcome(result)) {
                // Helm 已退出也可能留下执行中的删除钩子。保留开关与节点标记，交由管理员核查。
                restore = false;
                uninstallWarning = HOOK_WARNING;
                return new HelmResult(false, -1, null);
            }
            return result;
        } finally {
            if (restore) {
                // 补偿异常仅追加脱敏提示，保留原来的阻断原因或 Helm 退出码。
                restoreFlag(setting, opened);
            }
        }
    }

    @Override
    public String uninstallWarning() {
        return uninstallWarning;
    }

    /** 只接受目标设置的明确布尔值，并把取值和 Kubernetes 对象身份一起纳入比较。 */
    private static String flagVersion(GenericKubernetesResource flag) {
        if (flag == null || flag.getMetadata() == null || !FLAG.equals(flag.getMetadata().getName())
                || !NS.equals(flag.getMetadata().getNamespace())) {
            reject("找不到 Longhorn 卸载确认设置，已停止");
        }
        Object value = flag.get("value");
        if (!"true".equals(value) && !"false".equals(value)) {
            reject("Longhorn 删除确认开关取值异常，请核查 deleting-confirmation-flag");
        }
        return RELEASE_GUARD.versionOf(flag.getMetadata()) + value;
    }

    /** 打开请求若已送达但回执不明，不能凭事后读取的版本冒认写入并补偿。 */
    private String openFlag(GenericKubernetesResource flag) {
        try {
            return updateFlag(flag, "true");
        } catch (RuntimeException failure) {
            // 明确拒绝、对象不存在或版本冲突时没有本次写入，其余情况需核查实际开关值。
            if (!(failure instanceof KubernetesClientException apiError)
                    || !Set.of(400, 401, 403, 404, 409, 422).contains(apiError.getCode())) {
                uninstallWarning = FLAG_WARNING;
                log.warn("Longhorn 删除确认开关写入结果不明 cluster={}", cluster,
                        FailureDiagnostics.diagnostic(failure));
            }
            throw failure;
        }
    }

    /** 按刚读取的版本更新，校验回执仍是同一对象，且写入后版本和值均符合预期。 */
    private String updateFlag(GenericKubernetesResource flag, String value) {
        String uid = flag.getMetadata().getUid();
        String version = flag.getMetadata().getResourceVersion();
        flag.setAdditionalProperty("value", value);
        // 锁定读取版本进行条件更新，发生冲突不重试，不覆盖其他写入。
        GenericKubernetesResource updated = client.genericKubernetesResources(crd("settings")).inNamespace(NS)
                .resource(flag).lockResourceVersion(version).update();
        // 回执无效时无法证明写入归属，不能沿用旧版本继续卸载或补偿。
        String revision = flagVersion(updated);
        if (!uid.equals(updated.getMetadata().getUid()) || version.equals(updated.getMetadata().getResourceVersion())
                || !value.equals(updated.get("value"))) {
            reject("无法确认 Longhorn 删除确认开关的写入结果");
        }
        return revision;
    }

    /** 只允许在钩子已停止、开关仍处于本次写入的确切版本时关闭。 */
    private void restoreFlag(Resource<GenericKubernetesResource> setting, String opened) {
        try {
            // 新的卸载可能在检查期间启动，不能关闭其正在使用的开关。
            if (!hookStopped()) {
                uninstallWarning = HOOK_WARNING;
                return;
            }
            GenericKubernetesResource current = setting.get();
            String revision = flagVersion(current);
            if ("false".equals(current.get("value"))) {
                return;
            }
            if (!opened.equals(revision)) {
                uninstallWarning = FLAG_WARNING;
                log.warn("Longhorn 删除确认开关已变化，跳过恢复 cluster={}", cluster);
                return;
            }
            // 使用本次打开时的版本提交回退，返回异常或冲突均留下人工核查提示。
            updateFlag(current, "false");
        } catch (RuntimeException failure) {
            uninstallWarning = FLAG_WARNING;
            log.warn("Longhorn 卸载失败后无法恢复删除确认开关 cluster={}", cluster,
                    FailureDiagnostics.diagnostic(failure));
        }
    }

    /** Job 不存在或已明确终止才允许继续。没有活跃 Pod 也可能只是等待调度或准备重试。 */
    private boolean hookStopped() {
        // 只看当前 Chart 的固定 pre-delete Job，其他业务任务不影响 Longhorn。
        Job job = client.batch().v1().jobs().inNamespace(NS).withName(UNINSTALL_JOB).get();
        if (job == null) {
            return true;
        }
        JobStatus status = job.getStatus();
        if (job.getMetadata().getDeletionTimestamp() != null || status == null
                || status.getActive() != null && status.getActive() > 0
                || status.getTerminating() != null && status.getTerminating() > 0) {
            return false;
        }
        // 重试间隙也可能暂时没有 Pod，必须同时看到明确的成功或失败终态。
        return status.getConditions().stream().anyMatch(condition -> "True".equals(condition.getStatus())
                && ("Complete".equals(condition.getType()) || "Failed".equals(condition.getType())));
    }

    /** Helm 等待钩子超时可能仍返回正退出码，命令输出仅作内部判断，不能透传。 */
    private boolean uncertainOutcome(HelmResult result) {
        if (result == null || result.exitCode() < 0) {
            return true;
        }
        String output = result.output() == null ? "" : result.output().toLowerCase(Locale.ROOT);
        if (output.contains("timed out waiting") || output.contains("context deadline exceeded")) {
            return true;
        }
        try {
            // 正退出码也可能伴随尚未结束的钩子，只有终态明确才可按失败补偿。
            return !hookStopped();
        } catch (RuntimeException failure) {
            log.warn("Longhorn 卸载后无法确认钩子状态 cluster={}", cluster, FailureDiagnostics.diagnostic(failure));
            return true;
        }
    }

    /** 仅记录卸载前已存在的节点标记，不在 Helm 完成后重新扩大清理范围。 */
    private List<NodeMark> nodeMarks() {
        try {
            // 分页不完整时不从半份列表中推断清理范围。
            return RELEASE_GUARD.complete(client.nodes().withLabel(LABEL, "true").list())
                    .stream().map(NodeMark::of).toList();
        } catch (RuntimeException failure) {
            log.warn("Longhorn 卸载前无法列举节点 cluster={}", cluster, FailureDiagnostics.diagnostic(failure));
            return null;
        }
    }

    /** 无法核实身份、标记不完整或写入被拒时保留卸载成功，并提示核查未清理的节点。 */
    private void clearOwnedNodes(List<NodeMark> marks) {
        if (marks == null) {
            uninstallWarning = NODE_WARNING;
            return;
        }
        for (NodeMark mark : marks) {
            if (!clearMark(mark)) {
                uninstallWarning = NODE_WARNING;
            }
        }
    }
}
