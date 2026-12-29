package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Redis 适配器（OT-Container-Kit，`redis.redis.opstreelabs.in/v1beta2`）。
 *
 * <p>三种形态对应三个 CR（哨兵是两个）：
 * <ul>
 *   <li>STANDALONE → {@code Redis}</li>
 *   <li>SENTINEL → {@code RedisReplication}（数据节点数）+ {@code RedisSentinel}（哨兵固定 3）</li>
 *   <li>CLUSTER → {@code RedisCluster}（clusterSize = 主分片数）</li>
 * </ul>
 *
 * <p>密码只以 Secret 引用形式出现在 spec 里（`kubernetesConfig.redisSecret`），明文由
 * {@link MiddlewareInstanceService} 写进 Secret。
 */
@Component
public class RedisMiddlewareAdapter implements MiddlewareAdapter {

    static final String GROUP = "redis.redis.opstreelabs.in";
    static final String VERSION = "v1beta2";
    static final String DEFAULT_IMAGE = "quay.io/opstree/redis:v7.0.15";
    /** 哨兵容器要的是 sentinel 镜像：用 redis 镜像会以 standalone 起来、随后被探针判死循环重启 */
    static final String SENTINEL_IMAGE = "quay.io/opstree/redis-sentinel:v7.0.15";
    /** 业务指标的 exporter 边车（容器端口与 Service 的 targetPort 都用这个数字） */
    static final String EXPORTER_IMAGE = "quay.io/opstree/redis-exporter:v1.44.0";
    static final int EXPORTER_PORT = 9121;

    private static final int SENTINEL_COUNT = 3;

    static final CustomResourceDefinitionContext REDIS = crd("Redis", "redis");
    static final CustomResourceDefinitionContext REPLICATION = crd("RedisReplication", "redisreplications");
    static final CustomResourceDefinitionContext SENTINEL = crd("RedisSentinel", "redissentinels");
    static final CustomResourceDefinitionContext CLUSTER = crd("RedisCluster", "redisclusters");

    /** 返回关联的中间件类型编码。 */
    @Override
    public String code() {
        return "redis";
    }

    /** 将实例创建参数转换为待提交的资源定义。 */
    @Override
    public List<CrSpec> buildCreate(MiddlewareCreateRequestDTO req) {
        // 单机和分片模式各生成一个资源，哨兵模式需分别下发数据节点和哨兵资源。
        return switch (req.getMode()) {
            case "STANDALONE" -> List.of(new CrSpec(REDIS, resource(req, "Redis", baseSpec(req))));
            case "SENTINEL" -> buildSentinel(req);
            case "CLUSTER" -> buildCluster(req);
            default -> throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Redis 不支持的形态：" + req.getMode());
        };
    }

    private List<CrSpec> buildSentinel(MiddlewareCreateRequestDTO req) {
        Map<String, Object> repSpec = baseSpec(req);
        // 复制组至少包含两个数据节点，哨兵数量不计入此处的规模。
        repSpec.put("clusterSize", Math.max(2, replicas(req)));
        GenericKubernetesResource replication = resource(req, "RedisReplication", repSpec);

        // 哨兵单独构建配置，避免替换镜像和移除采集容器时改变数据节点。
        Map<String, Object> sentinelSpec = baseSpec(req);
        sentinelSpec.put("clusterSize", SENTINEL_COUNT);
        sentinelSpec.put("redisSentinelConfig", Map.of("redisReplicationName", req.getName()));
        sentinelSpec.remove("redisExporter");   // 哨兵 Pod 没有 exporter，别让 operator 去装
        @SuppressWarnings("unchecked")
        Map<String, Object> sentinelKc = (Map<String, Object>) sentinelSpec.get("kubernetesConfig");
        // 数据节点仍是 redis，哨兵必须是 redis-sentinel
        sentinelKc.put("image", Images.resolve(SENTINEL_IMAGE, req));
        GenericKubernetesResource sentinel = resource(req, "RedisSentinel", sentinelSpec);

        List<CrSpec> out = new ArrayList<>();
        // 先下发复制组，再下发通过实例名引用该复制组的哨兵。
        out.add(new CrSpec(REPLICATION, replication));
        out.add(new CrSpec(SENTINEL, sentinel));
        return out;
    }

    /** 每分片从节点数写在注解里：扩容分片数时按它重算从节点总数（Operator 的 follower.replicas 是总数） */
    static final String REPLICAS_PER_SHARD_ANNOTATION = "platform.coding/redis-replicas-per-shard";

    /** 预检和创建共用最小分片数及每个分片的默认从节点数。 */
    static int clusterShards(MiddlewareCreateRequestDTO req) {
        return Math.max(3, replicas(req));
    }

    static int followersPerShard(MiddlewareCreateRequestDTO req) {
        return req.getReplicasPerShard() == null ? 1 : Math.max(0, req.getReplicasPerShard());
    }

    private List<CrSpec> buildCluster(MiddlewareCreateRequestDTO req) {
        Map<String, Object> spec = baseSpec(req);
        // 请求的节点数在集群模式下表示分片数，与配额预检共用至少三个分片的规则。
        int shards = clusterShards(req);
        // 每个分片默认带一个从节点，显式指定零时允许无从节点。
        int perShard = followersPerShard(req);
        spec.put("clusterSize", shards);
        // RedisCluster 的 redisFollower.replicas 是**从节点总数**（不设时默认等于 clusterSize，即每分片 1 个）
        spec.put("redisFollower", Map.of("replicas", Math.multiplyExact(shards, perShard)));
        spec.put("clusterVersion", "v7");
        spec.put("persistenceEnabled", hasStorage(req));
        GenericKubernetesResource res = resource(req, "RedisCluster", spec);
        Map<String, String> anns = new LinkedHashMap<>();
        // 保留每分片的从节点数，扩容时据此重新计算从节点总数。
        anns.put(REPLICAS_PER_SHARD_ANNOTATION, String.valueOf(perShard));
        res.getMetadata().setAnnotations(anns);
        return List.of(new CrSpec(CLUSTER, res));
    }

    /** 公共 spec：镜像、资源、密码 Secret 引用、持久化。 */
    private Map<String, Object> baseSpec(MiddlewareCreateRequestDTO req) {
        Map<String, Object> kc = new LinkedHashMap<>();
        kc.put("image", Images.resolve(DEFAULT_IMAGE, req));
        kc.put("imagePullPolicy", "IfNotPresent");
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("requests", nonNullMap("cpu", req.getCpuRequest(), "memory", req.getMemoryRequest()));
        resources.put("limits", nonNullMap("cpu", req.getCpuLimit(), "memory", req.getMemoryLimit()));
        kc.put("resources", resources);
        kc.put("redisSecret", Map.of("name", secretName(req.getName()), "key", "password"));

        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("kubernetesConfig", kc);
        spec.put("podSecurityContext", Map.of("runAsUser", 1000, "fsGroup", 1000));
        // 业务指标（默认关）：redis-exporter 边车（9121）
        if (Boolean.TRUE.equals(req.getMetricsEnabled())) {
            // 基础配置按实例名生成采集参数，哨兵资源随后会移除此项。
            spec.put("redisExporter", exporterSpec(req.getName(), Images.resolve(EXPORTER_IMAGE, req)));
        }
        if (hasStorage(req)) {
            spec.put("storage", storageSpec(req));
        }
        return spec;
    }

    private Map<String, Object> storageSpec(MiddlewareCreateRequestDTO req) {
        Map<String, Object> claimSpec = new LinkedHashMap<>();
        claimSpec.put("accessModes", List.of("ReadWriteOnce"));
        claimSpec.put("resources", Map.of("requests", Map.of("storage", req.getStorageSize())));
        if (req.getStorageClass() != null && !req.getStorageClass().isBlank()) {
            claimSpec.put("storageClassName", req.getStorageClass());
        }
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("keepAfterDelete", true);
        // PVC 必须带平台标签：删除实例时用它找 PVC（operator 自己的标签不保证存在）
        storage.put("volumeClaimTemplate", Map.of(
                "metadata", Map.of("labels", Map.of(
                        "platform.coding/managed-by", "middleware",
                        "platform.coding/middleware-instance",
                        req.getInstanceId() == null ? "-" : req.getInstanceId())),
                "spec", claimSpec));
        return storage;
    }

    private GenericKubernetesResource resource(MiddlewareCreateRequestDTO req, String kind,
                                               Map<String, Object> spec) {
        GenericKubernetesResource res = new GenericKubernetesResource();
        res.setApiVersion(GROUP + "/" + VERSION);
        res.setKind(kind);
        ObjectMeta meta = new ObjectMeta();
        meta.setName(req.getName());
        meta.setNamespace(req.getNamespace());
        meta.setLabels(Map.of(
                "platform.coding/managed-by", "middleware",
                "platform.coding/middleware-instance",
                req.getInstanceId() == null ? "-" : req.getInstanceId()));
        res.setMetadata(meta);
        res.setAdditionalProperty("spec", spec);
        return res;
    }

    /** redis-exporter 边车定义（创建与「编辑时补开」共用）。 */
    static Map<String, Object> exporterSpec(String name, String image) {
        Map<String, Object> exporter = new LinkedHashMap<>();
        exporter.put("enabled", true);
        exporter.put("image", image);
        exporter.put("port", EXPORTER_PORT);
        exporter.put("resources", Map.of(
                "requests", Map.of("cpu", "50m", "memory", "64Mi"),
                "limits", Map.of("cpu", "100m", "memory", "128Mi")));
        // 口令从平台写的 Secret 取 —— 不带 REDIS_PASSWORD 时 exporter 的 INFO 会失败（redis_up=0）
        exporter.put("env", List.of(Map.of(
                "name", "REDIS_PASSWORD",
                "valueFrom", Map.of("secretKeyRef",
                        Map.of("name", name + "-credentials", "key", "password")))));
        return exporter;
    }

    /**
     * 编辑时补开业务指标：给数据 CR 补上 exporter（幂等）。哨兵 CR 不加 —— 哨兵 Pod 没有可导出的数据。
     */
    @Override
    public boolean ensureMetrics(GenericKubernetesResource live, CustomResourceDefinitionContext context,
                                 MiddlewareScaleRequestDTO req) {
        if ("RedisSentinel".equals(context.getKind())) {
            return false;
        }
        Map<String, Object> spec = specOf(live);
        if (spec.containsKey("redisExporter")) {
            return false;
        }
        // 补开监控只修改尚未配置采集的非哨兵资源，镜像按本次请求解析。
        spec.put("redisExporter", exporterSpec(req.getName(), Images.resolve(EXPORTER_IMAGE, req)));
        return true;
    }

    /** 声明实例操作使用的自定义资源上下文。 */
    @Override
    public List<CustomResourceDefinitionContext> contexts() {
        return List.of(REDIS, REPLICATION, SENTINEL, CLUSTER);
    }

    /** 将目标规模写入实例资源配置。 */
    @Override
    public void applyScale(GenericKubernetesResource live, CustomResourceDefinitionContext context,
                           MiddlewareScaleRequestDTO req) {
        Map<String, Object> spec = specOf(live);
        String kind = context.getKind();

        // 哨兵数固定 3：sentinel 侧永远不改 clusterSize，只允许改资源
        if ("RedisSentinel".equals(kind)) {
            updateResources(spec, req);
            return;
        }
        if ("RedisCluster".equals(kind) || "RedisReplication".equals(kind)) {
            if (req.getReplicas() == null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "缺少目标节点数");
            }
            int target = req.getReplicas();
            if ("RedisCluster".equals(kind)) {
                target = Math.max(3, target);
                int perShard = perShardOf(live);
                spec.put("redisFollower", Map.of("replicas", target * perShard));
            } else {
                target = Math.max(2, target);
            }
            spec.put("clusterSize", target);
            updateResources(spec, req);
            return;
        }
        // 单节点形态：只能改资源
        if (req.getReplicas() != null && req.getReplicas() != 1) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "单节点形态不支持调整节点数，只能改资源");
        }
        updateResources(spec, req);
    }

    @SuppressWarnings("unchecked")
    private void updateResources(Map<String, Object> spec, MiddlewareScaleRequestDTO req) {
        Object kc = spec.get("kubernetesConfig");
        if (kc instanceof Map<?, ?> kcMap) {
            Map<String, Object> kcm = (Map<String, Object>) kcMap;
            Map<String, Object> resources = new LinkedHashMap<>();
            resources.put("requests", nonNullMap("cpu", req.getCpuRequest(), "memory", req.getMemoryRequest()));
            resources.put("limits", nonNullMap("cpu", req.getCpuLimit(), "memory", req.getMemoryLimit()));
            kcm.put("resources", resources);
        }
    }

    /** 计算实例期望的 Pod 数量。 */
    @Override
    public Integer desiredPods(GenericKubernetesResource live, String kind) {
        if ("Redis".equals(kind)) {
            return 1;
        }
        Object size = specOf(live).get("clusterSize");
        if (!(size instanceof Number n)) {
            return null;
        }
        // 只有哨兵形态用 RedisReplication，且它必然另起 3 个哨兵 Pod
        if ("RedisReplication".equals(kind)) {
            return n.intValue() + SENTINEL_COUNT;
        }
        // RedisCluster：每个主分片 1 个 leader + N 个 follower
        if ("RedisCluster".equals(kind)) {
            return n.intValue() * (1 + perShardOf(live));
        }
        return n.intValue();
    }

    /**
     * 业务指标：redis-exporter 边车（9121）。selector 只选**数据 Pod** ——
     * 哨兵 Pod 的标签是 {@code app=<name>-sentinel}，没有 exporter，选进来只会得到 down 的 target。
     */
    @Override
    public MetricsSpec metricsSpec(String name, String kind, String instanceId) {
        return new MetricsSpec(EXPORTER_PORT, "/metrics", "http", "app=" + name);
    }

    /**
     * 生成查询实例状态使用的资源选择条件。
     *
     * @param name 目标名称
     */
    @Override
    public String statusSelector(String name, String kind) {        // OT-Container-Kit 给实例 Pod 打的标签是 app=<CR 名>（真集群验证时确认）；
        // 但 RedisSentinel 拉起的哨兵 Pod 是 app=<CR 名>-sentinel —— 只按 app=<name> 查，
        // 哨兵全 CrashLoop 时仍会因为两个数据节点就绪而误报 READY。
        if ("RedisSentinel".equals(kind)) {
            return "app in (" + name + "," + name + "-sentinel)";
        }
        return "app=" + name;
    }

    /**
     * 生成查询实例状态使用的资源选择条件。
     *
     * @param name 目标名称
     */
    @Override
    public String statusSelector(String name, String kind, String instanceId) {
        // 两个 CR 的 Pod 都带平台实例标签，按它取最稳（集合式 selector 在 fabric8 里只命中一部分）
        if (instanceId != null && !instanceId.isBlank()) {
            return "platform.coding/middleware-instance=" + instanceId;
        }
        return statusSelector(name, kind);
    }

    /** 读创建时写下的「每分片从节点数」，缺失按 1（= Operator 默认） */
    private static int perShardOf(GenericKubernetesResource live) {
        if (live.getMetadata() == null || live.getMetadata().getAnnotations() == null) {
            return 1;
        }
        String raw = live.getMetadata().getAnnotations().get(REPLICAS_PER_SHARD_ANNOTATION);
        if (raw == null) {
            return 1;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return 1;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> specOf(GenericKubernetesResource res) {
        Object spec = res.getAdditionalProperties().get("spec");
        return spec instanceof Map ? (Map<String, Object>) spec : new LinkedHashMap<>();
    }

    private static Map<String, Object> nonNullMap(String k1, String v1, String k2, String v2) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (v1 != null && !v1.isBlank()) {
            m.put(k1, v1);
        }
        if (v2 != null && !v2.isBlank()) {
            m.put(k2, v2);
        }
        return m;
    }

    private static boolean hasStorage(MiddlewareCreateRequestDTO req) {
        return req.getStorageSize() != null && !req.getStorageSize().isBlank();
    }

    private static int replicas(MiddlewareCreateRequestDTO req) {
        return req.getReplicas() == null ? 1 : req.getReplicas();
    }

    static String secretName(String name) {
        return name + "-credentials";
    }

    private static CustomResourceDefinitionContext crd(String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder()
                .withGroup(GROUP)
                .withVersion(VERSION)
                .withKind(kind)
                .withPlural(plural)
                .withScope("Namespaced")
                .build();
    }
}
