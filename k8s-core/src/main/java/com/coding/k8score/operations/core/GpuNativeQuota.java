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
        if (uid == null || namespace == null || !uid.equals(namespace.getMetadata().getUid())
                || namespace.getMetadata().getDeletionTimestamp() != null) {
            throw new IllegalStateException("GPU 配额的命名空间身份不匹配或已进入删除流程");
        }
    }

    static void checkOwner(HasMetadata obj, String ns, String uid) {
        if (!uid.equals(obj.getMetadata().getAnnotations().get(OWNER))
                || obj.getMetadata().getOwnerReferences().stream().noneMatch(o -> "v1".equals(o.getApiVersion())
                && "Namespace".equals(o.getKind()) && ns.equals(o.getName()) && uid.equals(o.getUid()))) {
            throw new IllegalStateException("GPU 配额对象已有其他所有者：" + obj.getMetadata().getName());
        }
    }

    static OwnerReference owner(String ns, String uid) {
        return new OwnerReferenceBuilder().withApiVersion("v1").withKind("Namespace").withName(ns).withUid(uid).build();
    }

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

    public static ResourceQuota read(KubernetesClient client,String ns) {
        return client.resourceQuotas().inNamespace(ns).withName(NAME).get();
    }

    public static ResourceQuota apply(KubernetesClient client, String ns, String uid, Map<String,Long> hard) {
        checkNamespace(client,ns,uid);
        return apply(client,ns,uid,hard,read(client,ns));
    }

    public static ResourceQuota apply(KubernetesClient client, String ns, String uid, Map<String,Long> hard, ResourceQuota live) {
        checkNamespace(client,ns,uid);
        ResourceQuota next = desired(live,ns,uid,hard);
        if (!next.equals(live)) {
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
        return api.resource(next).lockResourceVersion(live.getMetadata().getResourceVersion()).update();
    }

    static ResourceQuota desired(ResourceQuota live,String ns,String uid,Map<String,Long> hard) {
        ResourceQuota next;
        if (live == null) {
            next = new ResourceQuotaBuilder().withNewMetadata().withName(NAME).withNamespace(ns)
                    .addToOwnerReferences(owner(ns,uid)).addToAnnotations(OWNER,uid).endMetadata().withNewSpec().endSpec().build();
        }
        else {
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

    public static boolean effective(KubernetesClient client,String ns,String uid,Map<String,Long> hard) {
        checkNamespace(client,ns,uid);
        return effective(read(client,ns),ns,uid,hard);
    }

    public static boolean effective(ResourceQuota live,String ns,String uid,Map<String,Long> hard) {
        if (live == null || live.getStatus() == null || live.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        ResourceQuota expected = desired(live,ns,uid,hard);
        String keys = expected.getMetadata().getAnnotations().get(MANAGED_KEYS);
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

    public static Long used(ResourceQuota live,String resourceKey) {
        if (live == null || live.getStatus() == null) {
            return null;
        }
        Quantity amount = live.getStatus().getUsed().get("requests." + resourceKey);
        return amount == null ? null : amount.getNumericalAmount().longValueExact();
    }
}
