package com.coding.k8sserver.app;

import com.coding.common.audit.AuditTrail;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationResourceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformApplicationResource;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.Resource;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BinaryOperator;

/** 校验应用操作的目标和资源引用，并按归属限制清理范围。 */
@Component
@RequiredArgsConstructor
@Slf4j
public class AppTargetGuard {
    private final PlatformApplicationMapper applications;
    private final PlatformTenantNamespaceMapper allocations;
    private final PlatformApplicationResourceMapper resources;
    private final KubernetesClientFactory clients;
    private final ResourceAccessResolver access;
    private final ManifestApplier manifests;

    private static final Map<String, String> KINDS = Map.of(
            "Deployment", "apps/v1", "StatefulSet", "apps/v1", "Service", "v1",
            "ConfigMap", "v1", "Secret", "v1", "PersistentVolumeClaim", "v1",
            "HorizontalPodAutoscaler", "autoscaling/v2", "ServiceMonitor", "monitoring.coreos.com/v1",
            "HTTPRoute", "gateway.networking.k8s.io/v1", "TCPRoute", "gateway.networking.k8s.io/v1");

    private static CloudPlatformException deny(String message) {
        return new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, message);
    }

    /**
     * 检查应用操作所需的目标范围。
     *
     * @param ctx 包含应用、租户、命名空间 UID 及分配记录的执行上下文
     * @param cluster 预期的目标集群标识，须与执行上下文一致
     * @param namespace 资源所属的命名空间
     * @param appId 应用标识
     */
    public KubernetesClient require(AppExecutionContext ctx, String cluster, String namespace, String appId) {
        if (ctx == null || !StringUtils.hasText(ctx.appId()) || !StringUtils.hasText(ctx.tenantId())
                || !StringUtils.hasText(ctx.namespaceUid()) || !StringUtils.hasText(ctx.allocationId())
                || !Objects.equals(ctx.clusterId(), cluster) || !Objects.equals(ctx.namespace(), namespace)
                || !ctx.appId().equals(appId)) {
            throw deny("发布目标不完整或不匹配，请核对应用与命名空间分配");
        }
        // 先核对调用者是否有权以该租户身份执行应用操作。
        access.assertTenantOrPlatform(ctx.tenantId());
        // 用当前应用记录比对任务携带的执行上下文，拒绝已删除或目标已变更的应用。
        PlatformApplication app = applications.selectById(ctx.appId());
        // 重新查询目标空间的分配记录，后续同时比对分配 ID 和命名空间 UID。
        PlatformTenantNamespace allocation = allocations.selectByTenantClusterNs(ctx.tenantId(), cluster, namespace);
        // 执行上下文、分配记录和命名空间 UID 必须同时匹配，防止旧任务作用于同名新空间。
        if (app == null || app.getDeletedAt() != null || !ctx.equals(AppExecutionContext.from(app))
                || allocation == null || !ctx.allocationId().equals(allocation.getId())
                || !ctx.namespaceUid().equals(allocation.getNamespaceUid())) {
            throw deny("应用原命名空间分配已失效或变更");
        }
        // 命名空间 UID 由管理端客户端读取，应用资源操作使用租户的服务账号。
        Namespace ns =
                AuditTrail.verifying(() -> clients.getAdminClient(cluster).namespaces().withName(namespace).get());
        if (ns == null || ns.getMetadata().getDeletionTimestamp() != null
                || !ctx.namespaceUid().equals(ns.getMetadata().getUid())) {
            throw deny("目标命名空间已删除或重建");
        }
        AuditTrail.target(ctx.tenantId(), cluster, namespace);
        log.info("应用执行身份 app={} cluster={} namespace={} tenant={} identity=tenant-sa", appId, cluster, namespace, ctx.tenantId());
        // 通过归属校验后仍使用应用所属租户的凭据执行集群操作。
        return clients.getTenantClient(cluster, ctx.tenantId());
    }

    /** 获取访问应用目标的集群客户端。 */
    public KubernetesClient client(AppExecutionContext ctx, String cluster) {
        if (ctx == null) {
            throw deny("缺少应用执行上下文");
        }
        return require(ctx, cluster, ctx.namespace(), ctx.appId());
    }

    static void validate(AppExecutionContext ctx, String ns, String version, String kind, String name) {
        if (!ctx.namespace().equals(ns) || !StringUtils.hasText(name) || !StringUtils.hasText(kind)
                || !StringUtils.hasText(version) || !version.equals(KINDS.get(kind))) {
            throw deny("应用清单包含非授权资源或目标空间不匹配：" + kind + "/" + name);
        }
    }

    /** 校验应用引用的资源范围。 */
    public void validateRefs(AppExecutionContext ctx, List<AppObjectRefDTO> refs) {
        for (AppObjectRefDTO ref : refs) {
            validate(ctx, ref.getNamespace(), ref.getApiVersion(), ref.getKind(), ref.getName());
        }
    }

    /**
     * 在目标范围内按版本、资源种类和名称定位对象。
     *
     * @param version 资源 API 版本
     * @param kind 资源类型
     * @param name 资源名称
     */
    private record ObjectKey(String version, String kind, String name) {}

    // 新版本先登记再下发，不能让尚无 UID 的记录遮住历史版本已确认的对象身份。
    private Map<ObjectKey, PlatformApplicationResource> ledger(AppExecutionContext ctx) {
        HashMap<ObjectKey, PlatformApplicationResource> index = new HashMap<ObjectKey, PlatformApplicationResource>();
        Comparator<PlatformApplicationResource> order = Comparator.comparing((PlatformApplicationResource r) -> StringUtils.hasText(r.getObjectUid()))
                .thenComparing(PlatformApplicationResource::getRevision);
        for (PlatformApplicationResource row : resources.selectByApp(ctx.appId())) {
            if (!ctx.namespace().equals(row.getNamespace())) {
                continue;
            }
            ObjectKey key = new ObjectKey(row.getApiVersion(), row.getKind(), row.getName());
            index.merge(key, row, BinaryOperator.maxBy(order));
        }
        return index;
    }

    private static String expectedUid(Map<ObjectKey, PlatformApplicationResource> index,
                                      String kind, String name, String version) {
        PlatformApplicationResource row = index.get(new ObjectKey(version, kind, name));
        if (row == null) {
            throw deny("应用资源台账中未找到 " + kind + "/" + name);
        }
        return row.getObjectUid();
    }

    static void requireOwner(AppExecutionContext ctx, GenericKubernetesResource live, String expectedUid) {
        ObjectMeta meta = live.getMetadata();
        if (meta.getLabels() == null || !ctx.appId().equals(meta.getLabels().get("platform.coding/app"))
                || (expectedUid != null && !expectedUid.equals(meta.getUid()))) {
            throw deny("同名对象已变更或不属于本应用，已停止操作：" + live.getKind() + "/" + meta.getName());
        }
    }

    /**
     * 在写入前检查目标资源及归属。
     *
     * @param client 访问目标集群的客户端
     * @param ctx 用于核对应用归属和目标命名空间的执行上下文
     * @param manifest 写入前需检查目标范围及现有资源归属的 YAML 清单
     */
    public void preflight(KubernetesClient client, AppExecutionContext ctx, String manifest) {
        preflight(client, ctx, manifest, false);
    }

    /**
     * 在写入前检查目标资源及归属。
     *
     * @param client 访问目标集群的客户端
     */
    void preflight(KubernetesClient client, AppExecutionContext ctx, String manifest, boolean previewOnly) {
        List<GenericKubernetesResource> objects = ManifestApplier.parse(manifest);
        for (GenericKubernetesResource obj : objects) {
            ObjectMeta meta = obj.getMetadata();
            if (meta == null) {
                throw deny("应用资源缺少元数据");
            }
            validate(ctx, meta.getNamespace(), obj.getApiVersion(), obj.getKind(), meta.getName());
            // 清单没有线上 UID，此处先核对应用标签，下一轮再校验集群中的同名对象。
            requireOwner(ctx, obj, null);
        }
        Map<ObjectKey, PlatformApplicationResource> index = ledger(ctx);
        for (GenericKubernetesResource obj : objects) {
            String name = obj.getMetadata().getName();
            GenericKubernetesResource live = client.resource(obj).get();
            // 预览时新对象尚未入账，只有线上也不存在时才能按新建预检。
            if (previewOnly && live == null) {
                continue;
            }
            String uid = expectedUid(index, obj.getKind(), name, obj.getApiVersion());
            if (live != null) {
                // 核对线上对象的应用标签，台账记录了 UID 时还要排除同名重建。
                requireOwner(ctx, live, uid);
            }
        }
        HelmResult preview = manifests.preview(client, manifest, ctx.namespace());
        if (!preview.ok()) {
            // 拒绝原因会作为业务消息进入预检结果，不能透传集群返回的资源原文。
            throw deny(preview.failureMessage("租户身份发布预检失败"));
        }
    }

    /**
     * 收集已应用对象的资源引用。
     *
     * @param client 访问目标集群的客户端
     * @param ctx 用于核对应用归属和目标命名空间的执行上下文
     * @param manifest 已提交的资源清单，用于回查线上对象的 UID 和应用归属
     */
    public List<AppObjectRefDTO> appliedRefs(KubernetesClient client, AppExecutionContext ctx, String manifest) {
        return refs(client, ctx, manifest, null);
    }

    List<AppObjectRefDTO> retainedRefs(KubernetesClient client, AppExecutionContext ctx, String manifest) {
        // 保留对象沿用历史台账的 UID 校验，不能将同名重建的对象直接记为已发布。
        return refs(client, ctx, manifest, ledger(ctx));
    }

    private List<AppObjectRefDTO> refs(KubernetesClient client, AppExecutionContext ctx, String manifest,
                                       Map<ObjectKey, PlatformApplicationResource> existing) {
        return ManifestApplier.parse(manifest).stream().map(obj -> {
            validate(ctx, obj.getMetadata().getNamespace(), obj.getApiVersion(), obj.getKind(), obj.getMetadata().getName());
            String uid = existing == null ? null : expectedUid(existing, obj.getKind(), obj.getMetadata().getName(), obj.getApiVersion());
            GenericKubernetesResource live = client.resource(obj).get();
            if (live == null || !StringUtils.hasText(live.getMetadata().getUid())) {
                throw deny("无法确认已发布资源的 UID：" + obj.getKind());
            }
            // 新写入和保留的资源都要核对应用标签，保留资源还须匹配台账中已有的 UID。
            requireOwner(ctx, live, uid);
            AppObjectRefDTO ref = new AppObjectRefDTO();
            ref.setNamespace(ctx.namespace());
            ref.setName(obj.getMetadata().getName());
            ref.setApiVersion(obj.getApiVersion());
            ref.setKind(obj.getKind());
            ref.setObjectUid(live.getMetadata().getUid());
            return ref;
        }).toList();
    }

    /**
     * 按归属检查结果删除应用资源。
     *
     * @param client 访问目标集群的客户端
     * @param ctx 用于核对应用归属和目标命名空间的执行上下文
     * @param ref 要与应用资源台账及线上对象核对的资源引用
     */
    public void deleteOwned(KubernetesClient client, AppExecutionContext ctx, AppObjectRefDTO ref) {
        // 先从应用台账取得预期 UID，缺少记录时停止删除，历史记录无 UID 时还要核对管理标签。
        String uid = expectedUid(ledger(ctx), ref.getKind(), ref.getName(), ref.getApiVersion());
        Resource<GenericKubernetesResource> resource = client.genericKubernetesResources(ref.getApiVersion(), ref.getKind())
                .inNamespace(ctx.namespace()).withName(ref.getName());
        GenericKubernetesResource live = resource.get();
        if (live == null) {
            return;
        }
        // 删除前核对线上对象的应用标签和台账中已有的 UID，避免误删同名对象。
        requireOwner(ctx, live, uid);
        if (!StringUtils.hasText(uid) && !"true".equals(live.getMetadata().getLabels().get("platform.coding/managed"))) {
            throw deny("历史资源缺少 UID 和平台管理标签，无法确认归属：" + ref.getName());
        }
        if (!StringUtils.hasText(live.getMetadata().getResourceVersion())) {
            throw deny("无法确认待删除对象版本");
        }
        // 按刚核实的资源版本发起删除，校验后发生的并发修改会使本次删除失败。
        resource.lockResourceVersion(live.getMetadata().getResourceVersion()).delete();
    }
}
