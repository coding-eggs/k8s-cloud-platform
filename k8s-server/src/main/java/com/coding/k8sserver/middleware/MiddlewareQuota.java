package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 创建实例前检查命名空间的 CPU 与内存配额，沿用原有的 Pod 数估算规则。 */
final class MiddlewareQuota {
    private MiddlewareQuota() {
    }

    static void check(KubernetesClient client, MiddlewareCreateRequestDTO req) {
        List<ResourceQuota> quotas = client.resourceQuotas()
                .inNamespace(req.getNamespace()).list().getItems();
        if (quotas.isEmpty()) {
            return;
        }
        // 按各产品实际部署的 Pod 数同时估算请求量和上限。
        int n = quotaPodCount(req);
        BigDecimal needCpu = amount(req.getCpuRequest()).multiply(BigDecimal.valueOf(n));
        BigDecimal needMem = amount(req.getMemoryRequest()).multiply(BigDecimal.valueOf(n));

        for (ResourceQuota q : quotas) {
            if (q.getSpec() == null || q.getSpec().getHard() == null) {
                continue;
            }
            Map<String, Quantity> used = q.getStatus() == null || q.getStatus().getUsed() == null
                    ? Map.of() : q.getStatus().getUsed();
            // 对每条配额分别用硬限制减去已用量，未设对应限制的资源项跳过。
            checkQuota(q.getSpec().getHard().get("requests.cpu"), used.get("requests.cpu"), needCpu, "CPU");
            checkQuota(q.getSpec().getHard().get("requests.memory"), used.get("requests.memory"), needMem, "内存");
            // limits 配额也要看：只配 limits 的命名空间，requests 检查会放行
            BigDecimal needCpuLimit = amount(req.getCpuLimit()).multiply(BigDecimal.valueOf(n));
            BigDecimal needMemLimit = amount(req.getMemoryLimit()).multiply(BigDecimal.valueOf(n));
            checkQuota(q.getSpec().getHard().get("limits.cpu"), used.get("limits.cpu"), needCpuLimit, "CPU 上限");
            checkQuota(q.getSpec().getHard().get("limits.memory"), used.get("limits.memory"), needMemLimit, "内存上限");
        }
    }

    /**
     * 预检使用的 Pod 数：MySQL 每个数据节点还带一个 HAProxy；哨兵另加固定 3 个哨兵；
     * Milvus 集群形态每类组件各一个（queryNode 按用户节点数）+ operator 另起的 etcd。
     */
    static int quotaPodCount(MiddlewareCreateRequestDTO req) {
        if ("redis".equals(req.getCode()) && "CLUSTER".equals(req.getMode())) {
            // 每个分片都包含一个主节点，乘法溢出不能让大规格按负数通过预检。
            int perShard = Math.addExact(1, RedisMiddlewareAdapter.followersPerShard(req));
            return Math.multiplyExact(RedisMiddlewareAdapter.clusterShards(req), perShard);
        }
        int base = replicas(req);
        if ("milvus".equals(req.getCode())) {
            // proxy + mixCoord + dataNode + streamingNode（各 1）+ queryNode×N
            int components = "CLUSTER".equals(req.getMode()) ? 4 + base : 1;
            return components + milvusEtcdReplicas(req);
        }
        if ("SENTINEL".equals(req.getMode())) {
            return base + 3;
        }
        if ("mysql".equals(req.getCode())) {
            return base * 2;
        }
        return base;
    }

    /** 配额估算用的 etcd 副本数（与适配器同规则；越界留给适配器报错）。 */
    private static int milvusEtcdReplicas(MiddlewareCreateRequestDTO req) {
        Integer n = req.getEtcdReplicas();
        if (n == null) {
            return "CLUSTER".equals(req.getMode()) ? 3 : 1;
        }
        return Math.max(1, Math.min(3, n));
    }

    private static void checkQuota(Quantity hard, Quantity used, BigDecimal need, String label) {
        if (hard == null || need.signum() <= 0) {
            return;
        }
        BigDecimal remaining = hard.getNumericalAmount().subtract(amount(used));
        if (need.compareTo(remaining) > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "命名空间配额不足：" + label + " 需要 " + need.toPlainString()
                            + "，剩余 " + remaining.toPlainString());
        }
    }

    private static BigDecimal amount(Quantity q) {
        return q == null ? BigDecimal.ZERO : q.getNumericalAmount();
    }

    private static BigDecimal amount(String q) {
        return q == null || q.isBlank() ? BigDecimal.ZERO : new Quantity(q).getNumericalAmount();
    }

    private static int replicas(MiddlewareCreateRequestDTO req) {
        return req.getReplicas() == null ? 1 : Math.max(1, req.getReplicas());
    }
}
