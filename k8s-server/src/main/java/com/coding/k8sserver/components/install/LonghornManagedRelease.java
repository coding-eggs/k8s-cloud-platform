package com.coding.k8sserver.components.install;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8sserver.components.install.ComponentLifecycle.ManagedRelease;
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
import io.fabric8.kubernetes.api.model.storage.StorageClass;
import io.fabric8.kubernetes.api.model.storage.VolumeAttachment;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.V1StorageAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.base.ResourceDefinitionContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static com.coding.common.models.k8s.dto.LonghornPlan.LABEL;
import static com.coding.common.models.k8s.dto.LonghornPlan.NS;
import static com.coding.common.models.k8s.dto.LonghornPlan.RELEASE;
import static com.coding.common.models.k8s.dto.LonghornPlan.reject;

/**
 * 单次 Longhorn 发布的资源归属、节点标记、磁盘验收与卸载保护。
 * Helm 负责 CRD、工作负载和卸载钩子，平台只维护自己的节点标记。
 */
final class LonghornManagedRelease implements ManagedRelease {
    private static final String CREATE = "node.longhorn.io/create-default-disk";
    private static final String DRIVER = "driver.longhorn.io";
    private static final String FLAG = "deleting-confirmation-flag";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KubernetesClient client;
    private final String cluster;
    private final String action;
    private final LonghornPlan plan;

    /**
     * 从安装请求提取集群、操作和存储参数，供后续生命周期操作共用。
     *
     * @param client 访问目标集群的客户端
     * @param request 经完整批次校验的 Longhorn 单条发布请求
     */
    LonghornManagedRelease(KubernetesClient client, ComponentInstallRequestDTO request) {
        this.client = client;
        cluster = request.getClusterId();
        action = request.getAction();
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        Map<String, Object> values = spec.getValues();
        // 无论安装或卸载，先排除外部 release 和不允许接管的资源。
        checkOwnership();
        if ("UNINSTALL".equals(action)) {
            if (values == null || !RELEASE.equals(values.get("confirmRelease"))) {
                reject("缺少 Longhorn 卸载确认");
            }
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
                LonghornPreflight.inspect(client, plan, spec.getImageRegistryHost(), spec.getImageRegistryProject());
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

    /** 检查现有存储组件资源的管理归属。 */
    private void checkOwnership() {
        // 只有此集群的平台记录才允许接管，不能只根据 Helm 的发布名判断。
        List<Secret> secrets = releaseSecrets();
        // 同时核对实际运行的管理组件，识别没有对应发布记录的残留资源。
        DaemonSet ds = client.apps().daemonSets().inNamespace(NS).withName("longhorn-manager").get();
        if (secrets.isEmpty()) {
            // 缺少平台发布记录不等于集群未安装，先排除外部安装和残留资源。
            if (!"INSTALL".equals(action) || ds != null
                    || client.storage().v1().storageClasses().withName("longhorn").get() != null
                    || client.apiextensions().v1().customResourceDefinitions()
                    .withName("volumes.longhorn.io").get() != null) {
                reject("存在外部安装或残留的 Longhorn 资源，或找不到平台 release，已停止操作");
            }
        } else {
            // 同名发布的每个历史版本都必须属于当前平台集群。
            checkReleaseLabels(secrets);
            if (ds != null && !RELEASE.equals(ds.getMetadata().getAnnotations().get("meta.helm.sh/release-name"))) {
                reject("longhorn-manager 不属于平台 release");
            }
        }
        // 安装和升级需要特权工作负载，卸载无需再检查该准入标签。
        Namespace ns = client.namespaces().withName(NS).get();
        if (ns != null && !"UNINSTALL".equals(action)
                && !"privileged".equals(ns.getMetadata().getLabels()
                        .getOrDefault("pod-security.kubernetes.io/enforce", "privileged"))) {
            reject("longhorn-system 的 Pod 安全策略禁止特权组件");
        }
    }

    /** 查询固定命名空间内同名 Helm 发布的所有版本，兼用于归属检查和失败补偿判断。 */
    private List<Secret> releaseSecrets() {
        return client.secrets().inNamespace(NS).withLabel("owner", "helm").withLabel("name", RELEASE)
                .list().getItems();
    }

    /** 逐个核对平台标记、组件和集群，任一版本来源不符都拒绝接管。 */
    private void checkReleaseLabels(List<Secret> secrets) {
        for (Secret secret : secrets) {
            Map<String, String> labels = secret.getMetadata().getLabels();
            if (!"true".equals(labels.get("platform.coding/managed"))
                    || !"longhorn".equals(labels.get("platform.coding/component"))
                    || !cluster.equals(labels.get("platform.coding/cluster"))) {
                reject("Longhorn release 不属于当前平台集群，不能接管");
            }
        }
    }

    /** 仅同时具备平台标签、自动建盘标签和挂载点注解的节点可由平台清理。 */
    static boolean owned(Node node) {
        ObjectMeta meta = node.getMetadata();
        return "true".equals(meta.getLabels().get(LABEL)) && "true".equals(meta.getLabels().get(CREATE))
                && meta.getAnnotations().get(LABEL) != null;
    }

    /** 在最新节点上再次核对标记，保留其他标签和注解。 */
    private void clear(String name) {
        client.nodes().withName(name).edit(n -> {
            if (owned(n)) {
                n.getMetadata().getLabels().remove(LABEL);
                n.getMetadata().getLabels().remove(CREATE);
                n.getMetadata().getAnnotations().remove(LABEL);
            }
            return n;
        });
    }

    /** 只在 Helm 开始前失败或尚未留下发布记录时清理本次新增的标记。 */
    @Override
    public HelmResult install(Supplier<HelmResult> helm) {
        // 渲染及服务端预检期间资源可能变化，写入节点前再次确认归属。
        checkOwnership();
        List<String> added = new ArrayList<>();
        boolean started = false;
        boolean applied = false;
        try {
            // 在每次写入完成后再登记补偿对象，保留原本已由平台管理的节点。
            markNodes(added);
            started = true;
            // 标记完成后才允许 Helm 开始写入，执行结果决定是否验收或补偿。
            HelmResult result = helm.get();
            applied = result.ok();
            // 仅 Helm 成功后核对存储类、磁盘调度与 CSI 驱动。
            if (applied) {
                verifyDisks();
            }
            return result;
        } finally {
            // Helm 可能已经写入卷或部分资源。此时移除节点标签会中断 CSI，保留现场供同配置重试。
            if (!started || (!applied && releaseSecrets().isEmpty())) {
                // 只撤销本次成功标记的节点，不改动已有节点。
                added.forEach(this::clear);
            }
        }
    }

    /** 跳过已有标记的节点，仅在更新成功后将节点名加入补偿列表。 */
    private void markNodes(List<String> added) {
        for (String name : plan.nodes()) {
            Resource<Node> resource = client.nodes().withName(name);
            if (owned(resource.get())) {
                continue;
            }
            // 编辑回调按最新资源再核对一次标记，防止覆盖并发更新。
            resource.edit(n -> markNode(n, name));
            added.add(name);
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
        HashSet<String> classes = new HashSet<String>();
        classes.add("longhorn");
        // 除默认名称外，也要检查管理员自行创建的 Longhorn 存储类。
        client.storage().v1().storageClasses().list().getItems().stream()
                .filter(sc -> DRIVER.equals(sc.getProvisioner()))
                .forEach(sc -> classes.add(sc.getMetadata().getName()));
        for (PersistentVolumeClaim pvc : client.persistentVolumeClaims().inAnyNamespace().list().getItems()) {
            if (classes.contains(pvc.getSpec().getStorageClassName())) {
                reject("仍有 PVC 使用 Longhorn：" + pvc.getMetadata().getNamespace() + "/" + pvc.getMetadata().getName());
            }
        }
        // PVC 已删除的保留卷仍可能占用存储，同时按存储类和 CSI 驱动核对。
        for (PersistentVolume pv : client.persistentVolumes().list().getItems()) {
            if (classes.contains(pv.getSpec().getStorageClassName())
                    || (pv.getSpec().getCsi() != null && DRIVER.equals(pv.getSpec().getCsi().getDriver()))) {
                reject("仍有 Longhorn PV（含保留卷）：" + pv.getMetadata().getName());
            }
        }
        // 即使卷已删除，也不能在挂载记录仍存在时卸载驱动。
        for (VolumeAttachment va : client.storage().v1().volumeAttachments().list().getItems()) {
            if (DRIVER.equals(va.getSpec().getAttacher())) {
                reject("仍有 Longhorn 挂载：" + va.getMetadata().getName());
            }
        }
        // 具备快照 API 的集群还需排除已有的 Longhorn 快照内容。
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName("volumesnapshotcontents.snapshot.storage.k8s.io").get() != null) {
            requireNoSnapshots();
        }
        // 最后检查各命名空间的 Longhorn 自定义资源，遇到首个残留对象即停止。
        for (String plural : List.of("volumes", "replicas", "volumeattachments", "snapshots", "backups",
                "backupvolumes", "backingimages", "backupbackingimages", "systembackups", "systemrestores",
                "orphans")) {
            List<GenericKubernetesResource> items =
                    client.genericKubernetesResources(crd(plural)).inAnyNamespace().list().getItems();
            if (!items.isEmpty()) {
                reject("请先处理 Longhorn " + plural + "：" + items.getFirst().getMetadata().getName());
            }
        }
    }

    /** 只拒绝由 Longhorn 驱动管理的集群级快照内容。 */
    private void requireNoSnapshots() {
        ResourceDefinitionContext snapshots = new ResourceDefinitionContext.Builder()
                .withGroup("snapshot.storage.k8s.io")
                .withVersion("v1").withNamespaced(false).withPlural("volumesnapshotcontents").build();
        for (GenericKubernetesResource snapshot : client.genericKubernetesResources(snapshots).list().getItems()) {
            if (DRIVER.equals(snapshot.get("spec", "driver"))) {
                reject("仍有 Longhorn 卷快照内容：" + snapshot.getMetadata().getName());
            }
        }
    }

    /** 核对清理条件并执行组件卸载。 */
    @Override
    public HelmResult uninstall(Supplier<HelmResult> helm) {
        // 只有没有挂载、卷和快照占用时才能打开删除确认开关。
        requireEmpty();
        // 从当前集群读取删除确认设置，缺少该设置时禁止继续。
        Resource<GenericKubernetesResource> setting =
                client.genericKubernetesResources(crd("settings")).inNamespace(NS).withName(FLAG);
        GenericKubernetesResource flag = setting.get();
        if (flag == null) {
            reject("找不到 Longhorn 卸载确认设置，已停止");
        }
        boolean changed = !"true".equals(flag.getAdditionalProperties().get("value"));
        if (changed) {
            flag.setAdditionalProperty("value", "true");
            // 锁定刚读取的资源版本，避免覆盖同时提交的设置变更。
            client.genericKubernetesResources(crd("settings")).inNamespace(NS).resource(flag)
                    .lockResourceVersion(flag.getMetadata().getResourceVersion()).update();
        }
        boolean success = false;
        try {
            // 开关写入期间也可能产生新卷，交给 Helm 前再检查一次。
            requireEmpty();
            // 两次占用检查都通过后才调用 Helm，返回值决定是否需要恢复开关。
            HelmResult result = helm.get();
            success = result.ok();
            if (success) {
                // 卸载成功只移除本平台留下的节点标记。
                clearOwnedNodes();
            }
            return result;
        } finally {
            if (!success && changed) {
                // 失败时只回退本次改动的开关，保留用户原来的确认状态。
                restoreFlag(setting);
            }
        }
    }

    /** 卸载成功后只清理仍具备完整平台标记的节点。 */
    private void clearOwnedNodes() {
        for (Node n : client.nodes().withLabel(LABEL, "true").list().getItems()) {
            if (owned(n)) {
                clear(n.getMetadata().getName());
            }
        }
    }

    /** 重新读取开关，仅当其仍为开启状态时，使用最新版本关闭。 */
    private void restoreFlag(Resource<GenericKubernetesResource> setting) {
        GenericKubernetesResource current = setting.get();
        if (current != null && "true".equals(current.getAdditionalProperties().get("value"))) {
            current.setAdditionalProperty("value", "false");
            // 按重新读取的资源版本写回，发生冲突时不覆盖其他更新。
            client.genericKubernetesResources(crd("settings")).inNamespace(NS).resource(current)
                    .lockResourceVersion(current.getMetadata().getResourceVersion()).update();
        }
    }
}
