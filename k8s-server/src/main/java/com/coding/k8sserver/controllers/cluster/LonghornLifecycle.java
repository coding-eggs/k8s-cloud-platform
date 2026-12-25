package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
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

import static com.coding.common.models.k8s.dto.LonghornPlan.*;

/** Longhorn 专用边界。Helm 负责 CRD/工作负载和卸载钩子，平台只维护自己的节点标记。 */
final class LonghornLifecycle {
    private static final String CREATE = "node.longhorn.io/create-default-disk";
    private static final String DRIVER = "driver.longhorn.io";
    private static final String FLAG = "deleting-confirmation-flag";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final KubernetesClient client;
    private final String cluster;
    private final String action;
    private final LonghornPlan plan;

    static boolean matches(ComponentInstallRequestDTO request) {
        boolean lh = "longhorn".equals(request.getComponentCode());
        for (ReleaseInstallSpecDTO spec : request.getReleases()) {
            if (!lh && !"longhorn".equals(spec.getChartCode()) && !RELEASE.equals(spec.getReleaseName())
                    && !"UNINSTALL".equals(request.getAction())) {
                continue;
            }
            if (!lh || request.getReleases().size() != 1 || !"longhorn".equals(spec.getChartCode())
                    || !RELEASE.equals(spec.getReleaseName()) || !NS.equals(spec.getNamespace())
                    || !VERSION.equals(spec.getChartVersion()) || spec.getApplyMode() != null
                    || !List.of("INSTALL", "UPGRADE", "UNINSTALL").contains(request.getAction())) {
                reject("Longhorn 仅支持平台固定的 Chart、命名空间和 release");
            }
        }
        return lh;
    }

    /**
     * 从安装请求提取集群、操作和存储参数，供后续生命周期操作共用。
     *
     * @param client 访问目标集群的客户端
     */
    LonghornLifecycle(KubernetesClient client, ComponentInstallRequestDTO request) {
        this.client = client;
        cluster = request.getClusterId();
        action = request.getAction();
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        Map<String, Object> values = spec.getValues();
        checkOwnership();
        if ("UNINSTALL".equals(action)) {
            if (values == null || !RELEASE.equals(values.get("confirmRelease"))) {
                reject("缺少 Longhorn 卸载确认");
            }
            plan = null;
            return;
        }
        plan = values == null ? null : JSON.convertValue(values.get("platformLonghorn"), LonghornPlan.class);
        if (plan == null) {
            reject("缺少 Longhorn 磁盘配置");
        }
        plan.validate();
        for (Node node : client.nodes().list().getItems()) {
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
        LonghornPlan.Report report =
                LonghornPreflight.inspect(client, plan, spec.getImageRegistryHost(), spec.getImageRegistryProject());
        String problems = report.results().stream().filter(r -> !r.passed()).map(r -> r.node() + "：" + r.message())
                .collect(Collectors.joining("；"));
        if (!problems.isEmpty()) {
            reject(problems);
        }
    }

    Map<String, Object> values() {
        return plan.values();
    }

    /** 检查现有存储组件资源的管理归属。 */
    private void checkOwnership() {
        List<Secret> secrets =
                client.secrets().inNamespace(NS).withLabel("owner", "helm").withLabel("name", RELEASE).list().getItems();
        DaemonSet ds = client.apps().daemonSets().inNamespace(NS).withName("longhorn-manager").get();
        if (secrets.isEmpty()) {
            // 缺少平台发布记录不等于集群未安装，先排除外部安装和残留资源。
            if (!"INSTALL".equals(action) || ds != null || client.storage().v1().storageClasses().withName("longhorn").get() != null
                    || client.apiextensions().v1().customResourceDefinitions().withName("volumes.longhorn.io").get() != null) {
                reject("存在外部安装或残留的 Longhorn 资源，或找不到平台 release，已停止操作");
            }
        } else {
            for (Secret secret : secrets) {
                Map<String, String> labels = secret.getMetadata().getLabels();
                if (!"true".equals(labels.get("platform.coding/managed"))
                        || !"longhorn".equals(labels.get("platform.coding/component"))
                        || !cluster.equals(labels.get("platform.coding/cluster"))) {
                    reject("Longhorn release 不属于当前平台集群，不能接管");
                }
            }
            if (ds != null && !RELEASE.equals(ds.getMetadata().getAnnotations().get("meta.helm.sh/release-name"))) {
                reject("longhorn-manager 不属于平台 release");
            }
        }
        Namespace ns = client.namespaces().withName(NS).get();
        if (ns != null && !"UNINSTALL".equals(action)
                && !"privileged".equals(ns.getMetadata().getLabels().getOrDefault("pod-security.kubernetes.io/enforce", "privileged"))) {
            reject("longhorn-system 的 Pod 安全策略禁止特权组件");
        }
    }

    static boolean owned(Node node) {
        ObjectMeta meta = node.getMetadata();
        return "true".equals(meta.getLabels().get(LABEL)) && "true".equals(meta.getLabels().get(CREATE))
                && meta.getAnnotations().get(LABEL) != null;
    }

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

    /** 执行 Longhorn 安装流程。 */
    HelmResult install(Supplier<HelmResult> helm) {
        checkOwnership();
        ArrayList<String> added = new ArrayList<String>();
        boolean started = false;
        boolean applied = false;
        try {
            for (String name : plan.nodes()) {
                Resource<Node> resource = client.nodes().withName(name);
                if (owned(resource.get())) {
                    continue;
                }
                resource.edit(n -> {
                    ObjectMeta meta = n.getMetadata();
                    if (meta.getLabels().containsKey(LABEL) || meta.getLabels().containsKey(CREATE)
                            || meta.getAnnotations().containsKey(LABEL)) {
                        reject(name + " 的节点标记已变化，请重新检查");
                    }
                    meta.getLabels().put(LABEL, "true");
                    meta.getLabels().put(CREATE, "true");
                    meta.getAnnotations().put(LABEL, plan.diskPath());
                    return n;
                });
                added.add(name);
            }
            started = true;
            HelmResult result = helm.get();
            applied = result.ok();
            if (applied) {
                verifyDisks();
            }
            return result;
        } finally {
            // Helm 可能已经写入卷或部分资源。此时移除节点标签会中断 CSI，保留现场供同配置重试。
            if (!started || (!applied && client.secrets().inNamespace(NS).withLabel("owner", "helm").withLabel("name", RELEASE)
                    .list().getItems().isEmpty())) {
                added.forEach(this::clear);
            }
        }
    }

    private static ResourceDefinitionContext crd(String plural) {
        return new ResourceDefinitionContext.Builder().withGroup("longhorn.io").withVersion("v1beta2")
                .withNamespaced(true).withPlural(plural).build();
    }

    static boolean ready(GenericKubernetesResource node, String path) {
        if (node == null || !(node.get("spec", "disks") instanceof Map<?, ?> disks)
                || !(node.get("status", "diskStatus") instanceof Map<?, ?> status)) {
            return false;
        }
        for (Map.Entry<?, ?> entry : disks.entrySet()) {
            if (entry.getValue() instanceof Map<?, ?> spec && path.equals(spec.get("path"))
                    && Boolean.TRUE.equals(spec.get("allowScheduling"))
                    && status.get(entry.getKey()) instanceof Map<?, ?> state && state.get("conditions") instanceof List<?> conditions
                    && conditions.stream().anyMatch(c -> c instanceof Map<?, ?> condition
                    && "Ready".equals(condition.get("type")) && "True".equals(condition.get("status")))) {
                return true;
            }
        }
        return false;
    }

    private void verifyDisks() {
        V1StorageAPIGroupDSL storage = client.storage().v1();
        storage.storageClasses().withName("longhorn").waitUntilCondition(sc -> sc != null && DRIVER.equals(sc.getProvisioner()),
                90, TimeUnit.SECONDS);
        StorageClass sc = storage.storageClasses().withName("longhorn").get();
        // 核对已有存储类的回收策略、扩容开关和副本数，名称相同并不保证配置兼容。
        if (!"Retain".equals(sc.getReclaimPolicy()) || !"true".equals(String.valueOf(sc.getAllowVolumeExpansion()))
                || !Integer.toString(plan.replicas()).equals(sc.getParameters().get("numberOfReplicas"))
                || "true".equals(sc.getMetadata().getAnnotations().get("storageclass.kubernetes.io/is-default-class"))) {
            reject("Longhorn 存储类与平台配置不符，请检查副本数、回收策略、扩容及默认存储类设置");
        }
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> nodes =
                client.genericKubernetesResources(crd("nodes")).inNamespace(NS);
        for (String name : plan.nodes()) {
            try {
                nodes.withName(name).waitUntilCondition(n -> ready(n, plan.diskPath()), 90, TimeUnit.SECONDS);
                storage.csiNodes().withName(name).waitUntilCondition(n -> n != null && n.getSpec().getDrivers().stream()
                        .anyMatch(driver -> DRIVER.equals(driver.getName())), 90, TimeUnit.SECONDS);
            } catch (RuntimeException e) {
                throw new IllegalStateException("Helm 已执行，但 " + name + " 的 Longhorn 数据盘或 CSI 未就绪，请检查 " + plan.diskPath(), e);
            }
        }
    }

    /** 在继续操作前核对是否仍有存储资源。 */
    private void requireEmpty() {
        HashSet<String> classes = new HashSet<String>();
        classes.add("longhorn");
        client.storage().v1().storageClasses().list().getItems().stream().filter(sc -> DRIVER.equals(sc.getProvisioner()))
                .forEach(sc -> classes.add(sc.getMetadata().getName()));
        for (PersistentVolumeClaim pvc : client.persistentVolumeClaims().inAnyNamespace().list().getItems()) {
            if (classes.contains(pvc.getSpec().getStorageClassName())) {
                reject("仍有 PVC 使用 Longhorn：" + pvc.getMetadata().getNamespace() + "/" + pvc.getMetadata().getName());
            }
        }
        for (PersistentVolume pv : client.persistentVolumes().list().getItems()) {
            if (classes.contains(pv.getSpec().getStorageClassName())
                    || (pv.getSpec().getCsi() != null && DRIVER.equals(pv.getSpec().getCsi().getDriver()))) {
                reject("仍有 Longhorn PV（含保留卷）：" + pv.getMetadata().getName());
            }
        }
        for (VolumeAttachment va : client.storage().v1().volumeAttachments().list().getItems()) {
            if (DRIVER.equals(va.getSpec().getAttacher())) {
                reject("仍有 Longhorn 挂载：" + va.getMetadata().getName());
            }
        }
        if (client.apiextensions().v1().customResourceDefinitions().withName("volumesnapshotcontents.snapshot.storage.k8s.io").get() != null) {
            ResourceDefinitionContext snapshots = new ResourceDefinitionContext.Builder().withGroup("snapshot.storage.k8s.io")
                    .withVersion("v1").withNamespaced(false).withPlural("volumesnapshotcontents").build();
            for (GenericKubernetesResource snapshot : client.genericKubernetesResources(snapshots).list().getItems()) {
                if (DRIVER.equals(snapshot.get("spec", "driver"))) {
                    reject("仍有 Longhorn 卷快照内容：" + snapshot.getMetadata().getName());
                }
            }
        }
        for (String plural : List.of("volumes", "replicas", "volumeattachments", "snapshots", "backups",
                "backupvolumes", "backingimages", "backupbackingimages", "systembackups", "systemrestores", "orphans")) {
            List<GenericKubernetesResource> items =
                    client.genericKubernetesResources(crd(plural)).inAnyNamespace().list().getItems();
            if (!items.isEmpty()) {
                reject("请先处理 Longhorn " + plural + "：" + items.getFirst().getMetadata().getName());
            }
        }
    }

    /** 核对清理条件并执行组件卸载。 */
    HelmResult uninstall(Supplier<HelmResult> helm) {
        requireEmpty();
        Resource<GenericKubernetesResource> setting =
                client.genericKubernetesResources(crd("settings")).inNamespace(NS).withName(FLAG);
        GenericKubernetesResource flag = setting.get();
        if (flag == null) {
            reject("找不到 Longhorn 卸载确认设置，已停止");
        }
        boolean changed = !"true".equals(flag.getAdditionalProperties().get("value"));
        if (changed) {
            flag.setAdditionalProperty("value", "true");
            client.genericKubernetesResources(crd("settings")).inNamespace(NS).resource(flag)
                    .lockResourceVersion(flag.getMetadata().getResourceVersion()).update();
        }
        boolean success = false;
        try {
            requireEmpty();
            HelmResult result = helm.get();
            success = result.ok();
            if (success) {
                for (Node n : client.nodes().withLabel(LABEL, "true").list().getItems()) {
                    if (owned(n)) {
                        clear(n.getMetadata().getName());
                    }
                }
            }
            return result;
        } finally {
            if (!success && changed) {
                GenericKubernetesResource current = setting.get();
                if (current != null && "true".equals(current.getAdditionalProperties().get("value"))) {
                    current.setAdditionalProperty("value", "false");
                    client.genericKubernetesResources(crd("settings")).inNamespace(NS).resource(current)
                            .lockResourceVersion(current.getMetadata().getResourceVersion()).update();
                }
            }
        }
    }
}
