package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import java.util.*;

/** A dedicated, namespace-owned quota. */
public final class GpuNativeQuota {
    public static final String NAME = "platform-gpu-spec-quota";
    static final String OWNER = "platform.coding.com/gpu-quota-namespace-uid";
    private static final String MANAGED_KEYS = "platform.coding.com/gpu-quota-keys";
    public static final String REVISION = "platform.coding.com/gpu-quota-revision";
    private GpuNativeQuota() {}

    static void checkNamespace(KubernetesClient client, String ns, String uid) {
        Namespace namespace = client.namespaces().withName(ns).get();
        // 同名空间可能已重建，写入配额前必须核对原 UID 和删除状态。
        if (uid == null || namespace == null || !uid.equals(namespace.getMetadata().getUid())
                || namespace.getMetadata().getDeletionTimestamp() != null) {
            throw new IllegalStateException("GPU 配额的命名空间身份不匹配或已进入删除流程");
        }
    }

    static void checkOwner(HasMetadata obj, String ns, String uid) {
        // 归属注解和所有者引用都要指向当前命名空间，仅对象名称相同不足以确认归属。
        if (!uid.equals(obj.getMetadata().getAnnotations().get(OWNER))
                || obj.getMetadata().getOwnerReferences().stream().noneMatch(o -> "v1".equals(o.getApiVersion())
                && "Namespace".equals(o.getKind()) && ns.equals(o.getName()) && uid.equals(o.getUid()))) {
            throw new IllegalStateException("GPU 配额对象已有其他所有者：" + obj.getMetadata().getName());
        }
    }

    static OwnerReference owner(String ns, String uid) {
        return new OwnerReferenceBuilder().withApiVersion("v1").withKind("Namespace").withName(ns).withUid(uid).build();
    }

    /** 识别专用于 GPU 的配额。 */
    public static boolean isDedicated(ResourceQuota rq) {
        ObjectMeta meta = rq.getMetadata();
        if (meta == null || !NAME.equals(meta.getName()) || rq.getSpec() == null) {
            return false;
        }
        String uid = meta.getAnnotations().get(OWNER);
        String managed = meta.getAnnotations().get(MANAGED_KEYS);
        if (uid == null || managed == null || managed.isBlank()) {
            return false;
        }
        HashSet<String> keys = new HashSet<>(Arrays.asList(managed.split(",")));
        return keys.equals(rq.getSpec().getHard().keySet())
                && keys.stream().allMatch(k -> k.startsWith("requests." + DraInventory.PREFIX))
                && meta.getOwnerReferences().stream().anyMatch(o -> "v1".equals(o.getApiVersion())
                    && "Namespace".equals(o.getKind()) && uid.equals(o.getUid()) && Objects.equals(meta.getNamespace(),o.getName()));
    }

    /**
     * 读取命名空间原生 GPU 配额。
     *
     * @param client 访问目标集群的客户端
     * @param ns 要读取平台 GPU 配额的命名空间名称
     */
    public static ResourceQuota read(KubernetesClient client,String ns) {
        return client.resourceQuotas().inNamespace(ns).withName(NAME).get();
    }

    /**
     * 将 GPU 配额变更应用到命名空间。
     *
     * @param client 访问目标集群的客户端
     * @param ns 目标命名空间名称
     * @param uid 该命名空间的预期 UID，用于防止操作同名重建的空间
     * @param hard GPU 请求配额键到非负数量上限的映射
     */
    public static ResourceQuota apply(KubernetesClient client, String ns, String uid, Map<String,Long> hard) {
        checkNamespace(client,ns,uid);
        // 先读已有配额，写入流程会再次核对命名空间身份并使用这份对象的版本。
        return apply(client,ns,uid,hard,read(client,ns));
    }

    /**
     * 将 GPU 配额变更应用到命名空间。
     *
     * @param client 访问目标集群的客户端
     * @param ns 目标命名空间名称
     * @param uid 该命名空间的预期 UID，用于防止操作同名重建的空间
     * @param hard GPU 请求配额键到非负数量上限的映射
     * @param live 此前读取的配额对象，更新时沿用其资源版本，传 {@code null} 时尝试创建
     */
    public static ResourceQuota apply(KubernetesClient client, String ns, String uid, Map<String,Long> hard, ResourceQuota live) {
        checkNamespace(client,ns,uid);
        ResourceQuota next = desired(live,ns,uid,hard);
        if (!next.equals(live)) {
            // 只有目标内容发生变化时才递增平台配额版本，相同内容重放沿用原版本。
            long before = live == null ? 0L : Long.parseLong(live.getMetadata().getAnnotations().getOrDefault(REVISION,"0"));
            next.getMetadata().getAnnotations().put(REVISION,Long.toString(Math.incrementExact(before)));
        }
        NonNamespaceOperation<ResourceQuota, ResourceQuotaList, Resource<ResourceQuota>> api =
                client.resourceQuotas().inNamespace(ns);
        if (live == null) {
            return api.resource(next).create();
        }
        if (next.equals(live)) {
            return live;
        }
        // 提交时锁定读取到的 Kubernetes 资源版本，防止覆盖并发写入。
        return api.resource(next).lockResourceVersion(live.getMetadata().getResourceVersion()).update();
    }

    /** 构造本次写入的 GPU 配额对象。 */
    static ResourceQuota desired(ResourceQuota live,String ns,String uid,Map<String,Long> hard) {
        ResourceQuota next;
        if (live == null) {
            next = new ResourceQuotaBuilder().withNewMetadata().withName(NAME).withNamespace(ns)
                    .addToOwnerReferences(owner(ns,uid)).addToAnnotations(OWNER,uid).endMetadata().withNewSpec().endSpec().build();
        }
        else {
            // 修改现有配额前核对命名空间 UID 的归属注解和所有者引用，拒绝接管同名配额。
            checkOwner(live,ns,uid);
            if (live.getSpec() == null || !live.getSpec().getScopes().isEmpty() || live.getSpec().getScopeSelector() != null) {
                throw new IllegalStateException("GPU 配额不可使用选择性 scope");
            }
            next = new ResourceQuotaBuilder(live).build();
        }
        TreeMap<String, Quantity> values = new TreeMap<>(next.getSpec().getHard());
        TreeSet<String> managed = new TreeSet<String>();
        String previous = next.getMetadata().getAnnotations().get(MANAGED_KEYS);
        if (previous != null && !previous.isBlank()) {
            managed.addAll(Arrays.asList(previous.split(",")));
        }
        managed.addAll(hard.keySet());
        for (String key : hard.keySet()) {
            Long limit = hard.get(key);
            if (!key.startsWith("requests." + DraInventory.PREFIX) || limit == null || limit < 0) {
                throw new IllegalArgumentException("无效的 GPU ResourceQuota 键或上限：" + key);
            }
            values.put(key,new Quantity(limit.toString()));
        }
        next.getSpec().setHard(values);
        next.getMetadata().getAnnotations().put(MANAGED_KEYS,String.join(",",managed));
        return next;
    }

    /**
     * 核对命名空间的实际配额是否已按期望生效。
     *
     * @param client 访问目标集群的客户端
     * @param ns 目标命名空间名称
     * @param uid 该命名空间的预期 UID，用于防止操作同名重建的空间
     * @param hard GPU 请求配额键到非负数量上限的映射
     */
    public static boolean effective(KubernetesClient client,String ns,String uid,Map<String,Long> hard) {
        checkNamespace(client,ns,uid);
        // 回读目标配额，对照期望限制及控制器状态检查实际生效情况。
        return effective(read(client,ns),ns,uid,hard);
    }

    /** 核对命名空间的实际配额是否已按期望生效。 */
    public static boolean effective(ResourceQuota live,String ns,String uid,Map<String,Long> hard) {
        if (live == null || live.getStatus() == null || live.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        ResourceQuota expected = desired(live,ns,uid,hard);
        String keys = expected.getMetadata().getAnnotations().get(MANAGED_KEYS);
        // 每个受管键都要在期望值与状态上限中一致，控制器还必须已经返回用量。
        for (String key : keys.split(",")) {
            Quantity value = expected.getSpec().getHard().get(key);
            if (!same(value,live.getSpec().getHard().get(key)) || !same(value,live.getStatus().getHard().get(key))
                    || live.getStatus().getUsed().get(key) == null) {
                return false;
            }
        }
        return true;
    }

    private static boolean same(Quantity a,Quantity b) {
        return a != null && b != null && a.getNumericalAmount().compareTo(b.getNumericalAmount()) == 0;
    }

    /**
     * 从配额状态中读取 requests 前缀对应的资源使用量。
     *
     * @param live 实际查询到的配额对象
     * @param resourceKey 待统计的资源键
     * @return 精确的整数用量，缺少状态或对应使用量时返回 null
     * @throws ArithmeticException 用量不能精确表示为 long 时抛出
     */
    public static Long used(ResourceQuota live,String resourceKey) {
        if (live == null || live.getStatus() == null) {
            return null;
        }
        Quantity amount = live.getStatus().getUsed().get("requests." + resourceKey);
        return amount == null ? null : amount.getNumericalAmount().longValueExact();
    }
}
