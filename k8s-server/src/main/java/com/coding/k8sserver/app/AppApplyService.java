package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.k8score.operations.core.GpuQuotaRules;
import com.coding.k8sserver.services.BusinessPodPolicy;
import com.coding.k8sserver.services.BusinessCredentials;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppApplyRequestDTO;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppPruneRequestDTO;
import io.fabric8.kubernetes.client.KubernetesClient;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** 只做事实与落盘：apply 一次合并后的 manifest；prune 按平台给的清单删。 */
@Service
public class AppApplyService {

    /**
     * 副本数交接用的 fieldManager。HPA 开启时清单不写 {@code spec.replicas}；如果此前只有 platform-app 拥有该字段
     * （手动副本，或 HPA 还没改过它），SSA 省略它会把字段删掉、回默认 1 —— StatefulSet 会被缩到 1 个序号。
     * 所以先用这个 manager 按线上当前值认领一次（K8s SSA 文档「Transferring ownership」的做法），再正常 apply。
     */
    public static final String REPLICAS_HANDOVER_MANAGER = "platform-app-replicas-handover";
    private static final Set<String> SCALABLE_KINDS = Set.of("Deployment", "StatefulSet");

    private final AppGpuRelease gpu;
    private final BusinessCredentials credentials;
    private final TenantSchedulingGuard scheduling;
    private final ManifestApplier manifests;
    private final AppTargetGuard targets;

    public AppApplyService(ManifestApplier manifests, AppTargetGuard targets, AppGpuRelease gpu,
                            TenantSchedulingGuard scheduling, BusinessCredentials credentials) {
        this.credentials = credentials;
        this.gpu = gpu;
        this.scheduling = scheduling;
        this.manifests = manifests;
        this.targets = targets;
    }

    /**
     * 在提交应用资源之前预览变更。
     *
     * @param req 提供本次发布的执行上下文、目标集群和保留节点集合
     * @param client 访问目标集群的客户端
     * @param manifest 渲染得到的应用资源清单，核对保留对象后只预检本次发布的部分
     */
    public void preview(AppRenderRequestDTO req, KubernetesClient client, String manifest) {
        // 预览也要核对保留节点的线上身份，只有本次发布的对象进入后续检查。
        String changed = publishing(manifest, req.getRetainedNodes(), client, req.getContext(), new ArrayList<>());
        if (changed.isBlank()) {
            return;
        }
        // 预览时可核验尚未复制的依赖凭据来源，调度检查使用已套用 Pod 策略的清单。
        changed = BusinessPodPolicy.manifest(changed, req.getContext(), client, credentials, true);
        // 按当前身份检查变更对象的控制面容忍和节点绑定。
        scheduling.validateManifest(req.getClusterId(), changed);
        // 预览允许线上尚不存在的新对象，已有对象仍要比对资源台账。
        targets.preflight(client, req.getContext(), changed, true);
    }

    private String publishing(String manifest, Set<String> retainedNodes, KubernetesClient client,
                              AppExecutionContext context, List<AppObjectRefDTO> retained) {
        if (retainedNodes == null || retainedNodes.isEmpty()) {
            return manifest;
        }
        List<String> unchanged = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        for (String doc : AppRenderService.split(manifest)) {
            if (retainedNodes.contains(AppRenderService.nodeKey(doc))) {
                unchanged.add(doc);
            }
            else {
                changed.add(doc);
            }
        }
        if (!unchanged.isEmpty()) {
            // 用台账和线上 UID 核实保留对象，这些引用随发布结果返回，清单不再下发。
            retained.addAll(targets.retainedRefs(client, context, String.join("\n---\n", unchanged)));
        }
        return String.join("\n---\n", changed);
    }

    /** 把合并后的清单 SSA 到集群（fieldManager=platform-app）。 */
    public List<AppObjectRefDTO> apply(AppApplyRequestDTO req) {
        String manifest = filter(req.getManifest(), req.getOnlyKinds(), req.getSkipKinds());
        if (manifest.isBlank()) {
            return List.of();   // 过滤后没有对象：什么都不做
        }
        // 核实应用、当前分配及命名空间 UID，后续写入使用对应租户的客户端。
        KubernetesClient client = targets.client(req.getContext(), req.getClusterId());
        ArrayList<AppObjectRefDTO> retained = new ArrayList<AppObjectRefDTO>();
        // 将沿用的对象记入返回列表，只把剩余清单交给本次发布。
        manifest = publishing(manifest, req.getRetainedNodes(), client, req.getContext(), retained);
        if (manifest.isBlank()) {
            return retained;
        }
        // 重新检查凭据、卷和服务暴露条件，并在下发的 Pod 模板上关闭令牌自动挂载。
        manifest = BusinessPodPolicy.manifest(manifest, req.getContext(), client, credentials);
        // 正式写入要求清单中的对象已有台账记录，线上同名对象还要核实归属。
        targets.preflight(client, req.getContext(), manifest);
        // 渲染阶段已强制每个对象声明目标命名空间（AppRenderService），这里不需要默认命名空间
        // 恢复发布可能使用策略变更前渲染的清单，交接副本所有权和写入前必须重新检查。
        scheduling.validateManifest(req.getClusterId(), manifest);
        if (manifest.contains(GpuQuotaRules.SPEC_LABEL)) {
            try {
                // 清单包含 GPU 规格标签时，按应用租户核对本次发布所需的配额。
                gpu.check(req.getClusterId(), req.getContext().tenantId(), manifest, null);
            } catch (BusinessValidationException e) {
                throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, e.getMessage());
            } catch (IllegalArgumentException technical) {
                throw FailureDiagnostics.technical(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                        "应用 GPU 校验失败，请核对清单和 GPU 规格", technical);
            }
        }
        // 对省略副本数的已有工作负载，先按线上副本数交接字段所有权。
        handOverReplicas(client, manifest);
        // 按清单声明的命名空间执行 Server-Side Apply，只写入本次变更的对象。
        HelmResult r = manifests.applyServerSide(client, manifest, null);
        if (!r.ok()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "应用清单写入失败，请核对集群资源状态");
        }
        // 写入成功后回读线上 UID，与沿用的对象引用一起返回。
        retained.addAll(targets.appliedRefs(client, req.getContext(), manifest));
        return retained;
    }

    /**
     * 按 kind 过滤多文档清单。按 {@code ---} 行切文档、保留原文（不重新序列化，避免 YAML 1.1 取值被改写）；
     * 一个文档里任一对象不通过就整篇丢掉。两个集合都为空时原样返回。
     */
    static String filter(String manifest, Set<String> only, Set<String> skip) {
        if (manifest == null) {
            return "";
        }
        boolean hasOnly = only != null && !only.isEmpty();
        boolean hasSkip = skip != null && !skip.isEmpty();
        if (!hasOnly && !hasSkip) {
            return manifest;
        }
        List<String> kept = new ArrayList<>();
        for (String doc : DOC_SEPARATOR.split(manifest)) {
            List<GenericKubernetesResource> objs = ManifestApplier.parse(doc);
            if (objs.isEmpty()) {
                continue;
            }
            boolean pass = objs.stream().map(GenericKubernetesResource::getKind)
                    .allMatch(k -> (!hasOnly || only.contains(k)) && (!hasSkip || !skip.contains(k)));
            if (pass) {
                kept.add(doc.strip());
            }
        }
        return kept.isEmpty() ? "" : String.join("\n---\n", kept) + "\n";
    }

    private static final Pattern DOC_SEPARATOR =
            Pattern.compile("(?m)^---[ \\t]*(#.*)?\\r?$");

    /** 清单里不写 replicas 的 Deployment / StatefulSet：线上存在则先按线上副本交接所有权（见 {@link #REPLICAS_HANDOVER_MANAGER}） */
    void handOverReplicas(KubernetesClient client, String manifest) {
        for (GenericKubernetesResource obj : ManifestApplier.parse(manifest)) {
            if (!SCALABLE_KINDS.contains(obj.getKind()) || obj.getMetadata() == null) {
                continue;
            }
            Object spec = obj.getAdditionalProperties().get("spec");
            if (spec instanceof Map<?, ?> m && m.containsKey("replicas")) {
                continue;
            }
            String ns = obj.getMetadata().getNamespace();
            String name = obj.getMetadata().getName();
            Integer live = manifests.liveReplicas(client, obj.getApiVersion(), obj.getKind(), ns, name);
            if (live == null) {
                continue; // 新对象：没有可保留的副本
            }
            String handover = """
                    apiVersion: %s
                    kind: %s
                    metadata:
                      name: %s
                      namespace: %s
                    spec:
                      replicas: %d
                    """.formatted(obj.getApiVersion(), obj.getKind(), name, ns, live);
            HelmResult r = manifests.applyServerSide(client, handover, null, REPLICAS_HANDOVER_MANAGER);
            if (!r.ok()) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "交接副本数失败（" + obj.getKind() + "/" + name + "），为避免副本被重置未写入清单");
            }
        }
    }

    /**
     * 删除差集对象。PVC 默认跳过：它承载数据，误删不可恢复；只有节点被移除且用户显式勾选时才删。
     */
    public int prune(AppPruneRequestDTO req) {
        KubernetesClient client = targets.client(req.getContext(), req.getClusterId());
        targets.validateRefs(req.getContext(), req.getObjects());
        int deleted = 0;
        for (AppObjectRefDTO ref : req.getObjects()) {
            if ("PersistentVolumeClaim".equals(ref.getKind()) && !req.isDeletePvc()) {
                continue;
            }
            deleteObject(client, req.getContext(), ref);
            deleted++;
        }
        return deleted;
    }

    void deleteObject(KubernetesClient client, AppExecutionContext context, AppObjectRefDTO ref) {
        targets.deleteOwned(client, context, ref);
    }
}
