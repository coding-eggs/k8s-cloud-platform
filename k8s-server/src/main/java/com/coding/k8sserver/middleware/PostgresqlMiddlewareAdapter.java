package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * PostgreSQL 适配器（CloudNativePG，`postgresql.cnpg.io/v1`）。
 *
 * <p>两种形态：
 * <ul>
 *   <li>SINGLE → {@code instances: 1}（单实例，无容错）；</li>
 *   <li>HA → {@code instances: 3/5}（一主多备，CNPG 自管 failover）。</li>
 * </ul>
 *
 * <p><b>凭据</b>：Operator 生成 {@code <cr>-app} Secret（含 user/password/host/port/dbname），平台不写口令。
 *
 * <p><b>镜像</b>：显式写 {@code spec.imageName}。<b>2026-11-17 起不再用 Operator 默认值</b> ——
 * 默认值在 {@code ghcr.io}，走平台 Harbor 的环境拉不到（Harbor 有 ghcr 项目，但 operator 不会自己去
 * 那儿取），而且版本不可控。钉版本后「换 PG 版本」是一次显式的改动，不是升 operator 的副作用。
 */
@Component
public class PostgresqlMiddlewareAdapter implements MiddlewareAdapter {

    private static final String GROUP = "postgresql.cnpg.io";
    private static final String VERSION = "v1";

    /** CNPG 默认库名/属主（= 应用账号名），平台不改它 */
    static final String APP_DATABASE = "app";

    /**
     * 实例镜像。改这里就是换 PG 大版本，同步改 {@code scripts/harbor-replication.py} 的 IMAGES 表。
     * CNPG 官方镜像按 {@code <major>.<minor>} 打 tag。
     */
    static final String POSTGRES_IMAGE = "ghcr.io/cloudnative-pg/postgresql:18.2";

    static final CustomResourceDefinitionContext CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup(GROUP).withVersion(VERSION)
            .withKind("Cluster").withPlural("clusters")
            .withScope("Namespaced").build();

    /** 返回关联的中间件类型编码。 */
    @Override
    public String code() {
        return "postgresql";
    }

    /** 声明实例是否使用平台提供的口令。 */
    @Override
    public boolean usesPlatformPassword() {
        return false;   // CNPG 生成 <cr>-app
    }

    /** 将实例创建参数转换为待提交的资源定义。 */
    @Override
    public List<CrSpec> buildCreate(MiddlewareCreateRequestDTO req) {
        Map<String, Object> spec = new LinkedHashMap<>();
        spec.put("imageName", Images.resolve(POSTGRES_IMAGE, req));
        // 初始化时创建应用数据库和同名属主，并通过初始化语句授予该账号超级用户权限。
        spec.put("bootstrap", bootstrap());
        // 高可用模式至少部署三个实例，其他模式固定为一个实例。
        spec.put("instances", instancesOf(req));
        // 数据卷未指定容量时使用 10Gi，只有显式配置时才指定存储类。
        spec.put("storage", storageOf(req));
        spec.put("resources", resourcesOf(req));
        // 不写 spec.monitoring.enablePodMonitor：CNPG 0.29 已把它标为 deprecated（"请自己管理 PodMonitor"）。
        // 平台统一用 Service + ServiceMonitor 采业务指标（见 metricsSpec），与其它中间件同一条路径。
        return List.of(new CrSpec(CRD, resource(req, "Cluster", spec)));
    }

    /**
     * 业务指标：CNPG 的 exporter 是 instance manager 内置的（容器端口名 {@code metrics} = 9187），
     * 平台按 pod 选择器建 Service + ServiceMonitor（真集群验证：服务端口 9187 抓取正常）。
     */
    @Override
    public MetricsSpec metricsSpec(String name, String kind, String instanceId) {
        return new MetricsSpec(9187, "/metrics", "http", statusSelector(name, kind));
    }

    /** 声明实例操作使用的自定义资源上下文。 */
    @Override
    public List<CustomResourceDefinitionContext> contexts() {
        return List.of(CRD);
    }

    /** 将目标规模写入实例资源配置。 */
    @Override
    public void applyScale(GenericKubernetesResource live, CustomResourceDefinitionContext context,
                           MiddlewareScaleRequestDTO req) {
        Map<String, Object> spec = specOf(live);
        if (req.getReplicas() != null) {
            if ("SINGLE".equals(req.getMode()) && req.getReplicas() != 1) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "单实例形态不支持调整节点数；要扩容请删除后按「主备」重建");
            }
            if (!"SINGLE".equals(req.getMode())) {
                spec.put("instances", Math.max(3, req.getReplicas()));
            }
        }
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("requests", nonNullMap("cpu", req.getCpuRequest(), "memory", req.getMemoryRequest()));
        resources.put("limits", nonNullMap("cpu", req.getCpuLimit(), "memory", req.getMemoryLimit()));
        spec.put("resources", resources);
    }

    /**
     * 生成查询实例状态使用的资源选择条件。
     *
     * @param name 目标名称
     */
    @Override
    public String statusSelector(String name, String kind) {
        // 只数实例 Pod：initdb/join 等 Job Pod 也带 cnpg.io/cluster 标签，
        // 不过滤会把 Completed 的 Job 算进"未就绪"（真集群验证：3 实例被数成 5 个）
        return "cnpg.io/cluster=" + name + ",cnpg.io/podRole=instance";
    }

    /** 计算实例期望的 Pod 数量。 */
    @Override
    public Integer desiredPods(GenericKubernetesResource live, String kind) {
        Object instances = specOf(live).get("instances");
        return instances instanceof Number n ? n.intValue() : null;
    }

    /**
     * 生成识别实例持久卷声明的选择条件。
     *
     * @param name 目标名称
     */
    @Override
    public String pvcSelector(String name, String instanceId) {
        return "cnpg.io/cluster=" + name;
    }

    // ==================== 内部 ====================

    /**
     * 默认账号（CNPG 由 {@code initdb} 建出来的 {@code app}）提为 SUPERUSER。
     *
     * <p>CNPG 的 {@code app} 账号**不是 superuser**，默认也没有 CREATEDB —— 用户拿平台给的默认凭据
     * 连上去 {@code CREATE DATABASE} 直接 {@code permission denied to create database}
     * （2026-10-27 实报）。实例是租户自己建的，默认账号就给最高权限（2026-10-27 用户明确要求），
     * 能建库/建角色/装扩展，不用再逐项补。
     *
     * <p>{@code postInitSQL} 是 CNPG 里少数几条**以 superuser 身份**执行的地方（只在 initdb 后跑一次）。
     * 库名与属主显式写死，保证 ALTER ROLE 的对象与 operator 生成的账号一致。
     * （{@code enableSuperuserAccess} 仍保持默认 false：那是 operator 给 {@code postgres} 单独发口令的
     * 开关，与这里无关，开了反而多一个平台不管的账号。）
     */
    private static Map<String, Object> bootstrap() {
        return Map.of("initdb", Map.of(
                "database", APP_DATABASE,
                "owner", APP_DATABASE,
                "postInitSQL", List.of("ALTER ROLE " + APP_DATABASE + " SUPERUSER;")));
    }

    private static int instancesOf(MiddlewareCreateRequestDTO req) {
        int replicas = req.getReplicas() == null ? 1 : req.getReplicas();
        return "HA".equals(req.getMode()) ? Math.max(3, replicas) : 1;
    }

    private static Map<String, Object> storageOf(MiddlewareCreateRequestDTO req) {
        Map<String, Object> storage = new LinkedHashMap<>();
        storage.put("size", req.getStorageSize() == null || req.getStorageSize().isBlank()
                ? "10Gi" : req.getStorageSize());
        if (req.getStorageClass() != null && !req.getStorageClass().isBlank()) {
            storage.put("storageClass", req.getStorageClass().trim());
        }
        return storage;
    }

    private static Map<String, Object> resourcesOf(MiddlewareCreateRequestDTO req) {
        Map<String, Object> resources = new LinkedHashMap<>();
        resources.put("requests", nonNullMap("cpu", req.getCpuRequest(), "memory", req.getMemoryRequest()));
        resources.put("limits", nonNullMap("cpu", req.getCpuLimit(), "memory", req.getMemoryLimit()));
        return resources;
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
}
