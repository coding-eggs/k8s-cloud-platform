package com.coding.platformapi.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.Line;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.middleware.MiddlewareExposure.Endpoint;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import com.coding.platformapi.models.ObjectStorageBucketRef;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.ObjectStorageCreateBucket;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.ObjectStorageService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.middleware.MiddlewareConnections.credential;
import static com.coding.platformapi.middleware.MiddlewareConnections.host;
import static com.coding.platformapi.middleware.MiddlewareConnections.line;
import static com.coding.platformapi.middleware.MiddlewareConnections.svc;
import static com.coding.platformapi.middleware.MiddlewareConnections.view;

/** Milvus 在创建前准备对象存储，并根据鉴权开关选择应用依赖的凭据。 */
@Component("milvus")
@Slf4j
public final class MilvusProductHandler implements MiddlewareProductHandler {
    private final ObjectStorageService objectStorage;
    private final ClusterComponentService components;
    private final JsonMapper jsonMapper;

    public MilvusProductHandler(ObjectStorageService objectStorage, ClusterComponentService components,
                                JsonMapper jsonMapper) {
        this.objectStorage = objectStorage;
        this.components = components;
        this.jsonMapper = jsonMapper;
    }

    @Override
    public void validateCreate(MiddlewareCreateRequest req) {
        // 拦截越界值后再建桶，避免由执行面拒绝已准备存储的请求。
        if (req.getEtcdReplicas() != null && (req.getEtcdReplicas() < 1 || req.getEtcdReplicas() > 3)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "etcd 节点数只能是 1~3");
        }
    }

    @Override
    public Prepared prepareCreate(MiddlewareCreateRequest req, String operator, String tenantId, String name) {
        String type = req.getObjectStorageType();
        if (isBlank(type)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "请选择对象存储来源");
        }
        if ("CUSTOM".equals(type)) {
            if (isBlank(req.getObjectStorageEndpoint()) || isBlank(req.getObjectStorageBucket())
                    || isBlank(req.getObjectStorageAccessKey()) || isBlank(req.getObjectStorageSecretKey())) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "自带 S3 需要填 endpoint / 桶名 / AccessKey / SecretKey");
            }
            return new StorageGrant(type, hostPort(req.getObjectStorageEndpoint()),
                    req.getObjectStorageBucket(), null,
                    req.getObjectStorageAccessKey(), req.getObjectStorageSecretKey(),
                    Boolean.TRUE.equals(req.getObjectStorageUseSsl()), null);
        }
        if (!"PLATFORM".equals(type)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "不支持的对象存储来源：" + type);
        }
        // 平台桶必须挂在租户名下：租户作用域统一取顶栏（资源上下文 store）的租户，前端每个请求都带 tenantId；
        // 平台视图下顶栏会 ensureDefaults 到第一个可用租户，确实没有租户时 UI 直接禁用「平台对象存储」。
        if (isBlank(tenantId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "平台对象存储的桶必须归属某个租户，请先在顶栏选择租户（或改用「自带 S3」）");
        }
        // 只有选用平台桶才需要当前集群的对象存储能力。
        String reason = components.seaweedUnavailableReason(req.getClusterId());
        if (reason != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "无法使用平台对象存储：" + reason);
        }
        ObjectStorageCreateBucket body = new ObjectStorageCreateBucket();
        body.setClusterId(req.getClusterId());
        body.setTenantId(tenantId);
        body.setName("milvus-" + name);
        body.setDisplayName("Milvus " + name);
        // 台账中的容量是字符串，平台桶使用字节配额。
        long quota = quantityBytes(req.getStorageSize());
        // 0 = 没填/识别不了；createBucket 对 <=0 会直接拒，所以转成 null（= 桶不限容量）
        body.setQuotaBytes(quota <= 0 ? null : quota);
        // 准备结果返回前，调用方还没有补偿句柄。失败时只回收此次创建的租户桶及其凭据。
        ObjectStorageBucketView bucket = objectStorage.createBucket(body, operator);
        try {
            return prepareGrant(req, operator, type, bucket);
        } catch (RuntimeException failure) {
            MiddlewareBuckets.deleteQuietly(objectStorage, bucket.getId(), operator);
            throw failure;
        }
    }

    /** 凭据和地址都准备妥当后才把清理责任交给创建流程。 */
    private StorageGrant prepareGrant(MiddlewareCreateRequest req, String operator, String type,
                                       ObjectStorageBucketView bucket) {
        ObjectStorageBucketRef ref = new ObjectStorageBucketRef();
        ref.setBucketId(bucket.getId());
        // 使用本次新建的桶标识申请访问凭据，凭据不进配置快照。
        ObjectCredentialDTO credential = objectStorage.issueCredential(ref, operator);
        // 以平台实际地址决定是否启用 SSL，传给执行面时只保留主机和端口。
        String raw = objectStorage.s3Endpoint(req.getClusterId());
        if (isBlank(raw)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "平台对象存储入口不可用");
        }
        // CR 里的 endpoint 只能是 host:port（operator 自己按 useSSL 补默认端口）；scheme 只用来定 TLS
        String bucketId = bucket.getId();
        return new StorageGrant(type, hostPort(raw), bucket.getBucket(), bucketId,
                credential.getAccessKey(), credential.getSecretKey(), raw.startsWith("https://"),
                () -> MiddlewareBuckets.deleteQuietly(objectStorage, bucketId, operator));
    }

    @Override
    public MiddlewareConnectionDTO connection(PlatformMiddlewareInstance instance) {
        String name = instance.getName();
        String ns = instance.getNamespace();
        List<Line> endpoints = new ArrayList<>();
        List<Line> credentials = new ArrayList<>();
        endpoints.add(line("gRPC", svc(ns, name + "-milvus", 19530)));
        endpoints.add(line("指标 / 健康检查", svc(ns, name + "-milvus", 9091)));
        // 旧实例的桶、鉴权和凭据名称均按自己的配置快照解析。
        Map<String, Object> spec = parseSpec(instance.getSpecJson());
        // 从实例快照读取桶名，旧配置没有桶名时仍可展示平台存储类型。
        String bucket = text(spec.get("objectStorageBucket"));
        // 自带 S3 显示端点和桶名，平台存储只展示桶信息。
        String storage = "CUSTOM".equals(text(spec.get("objectStorageType")))
                ? "自带 S3 " + text(spec.get("objectStorageEndpoint")) + " / 桶 " + bucket
                : (bucket == null ? "平台对象存储" : "平台桶 " + bucket);
        credentials.add(line("对象存储", storage
                + "；凭据在 Secret " + name + "-milvus-storage（accesskey / secretkey）"));
        boolean auth = Boolean.TRUE.equals(spec.get("authEnabled"));
        if (auth) {
            credentials.add(line("用户名 / 密码",
                    "root；Secret " + name + "-milvus-auth（键 username / password）"));
        }
        String note = auth
                ? "已开启鉴权：客户端连接需带 root 口令（见上面的 Secret）。"
                : "Milvus 默认未开启鉴权；对外暴露前请用命名空间或网格策略控制访问。";
        // 开启鉴权时注入 root 账号，旧的无鉴权实例继续使用存储凭据引用。
        ConnInfo info = ConnInfo.of(instance.getCode(), host(ns, name + "-milvus"), 19530)
                .secret(credential(instance, auth), auth ? "username" : "accesskey", auth ? "password" : "secretkey")
                .build();
        return view(instance, endpoints, credentials, note, info);
    }

    @Override
    public MiddlewareExposure exposure(PlatformMiddlewareInstance instance, Map<String, Object> spec) {
        // 配置对外访问时只开放 gRPC，鉴权提示由返回列表的步骤处理。
        return MiddlewareExposure.supported(new Endpoint("grpc", "gRPC", instance.getName() + "-milvus", 19530, "TCP"));
    }

    @Override
    public boolean unauthenticated(PlatformMiddlewareInstance instance) {
        // 保留列表页的解析时机及快照读取规则，不把鉴权提示作为写入前置条件。
        return !Boolean.TRUE.equals(AppSnapshot.parseMap(instance.getSpecJson()).get("authEnabled"));
    }

    /** 旧实例缺少配置或解析失败时保持未开启鉴权的连接语义。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseSpec(String specJson) {
        if (specJson == null || specJson.isBlank()) {
            return Map.of();
        }
        try {
            return jsonMapper.readValue(specJson, Map.class);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String text(Object o) {
        return o == null ? null : String.valueOf(o);
    }

    /**
     * 本次创建的对象存储授权，明文凭据只传给执行面。
     *
     * @param type 平台桶或自带 S3
     * @param endpoint 去掉协议及路径的服务地址
     * @param bucket 对象存储中的桶名
     * @param bucketId 平台桶标识，自带 S3 为空
     * @param accessKey 本次访问密钥标识
     * @param secretKey 本次访问密钥
     * @param useSsl 执行面连接对象存储时是否使用 SSL
     * @param reclaim 回收本次新建桶的动作，自带 S3 为空
     */
    private record StorageGrant(String type, String endpoint, String bucket, String bucketId,
                                String accessKey, String secretKey, boolean useSsl, Runnable reclaim)
            implements Prepared {
        @Override
        public void writeSpec(MiddlewareCreateRequest request, Map<String, Object> spec) {
            // 只保存资源规格和存储位置，不保存访问密钥。
            spec.put("etcdReplicas", request.getEtcdReplicas());
            spec.put("localStorageSize", request.getLocalStorageSize());
            spec.put("objectStorageType", type);
            spec.put("objectStorageBucket", bucket);
            spec.put("objectStorageBucketId", bucketId);
            spec.put("objectStorageEndpoint", endpoint);
        }

        @Override
        public void configureCreate(MiddlewareCreateRequestDTO dto) {
            dto.setObjectStorageType(type);
            dto.setObjectStorageEndpoint(endpoint);
            dto.setObjectStorageBucket(bucket);
            dto.setObjectStorageAccessKey(accessKey);
            dto.setObjectStorageSecretKey(secretKey);
            dto.setObjectStorageUseSsl(useSsl);
        }

        @Override
        public void onFailure(boolean k8sCalled) {
            if (bucketId == null) {
                return;
            }
            if (k8sCalled) {
                // 网络异常也可能发生在资源已创建之后，不能删除实例仍在使用的数据。
                log.warn("Milvus 实例创建失败，保留对象存储桶 {}（集群侧可能已经建成），请人工核对", bucket);
                return;
            }
            // 还未下发，只有本次新建的平台桶可以回收。
            reclaim.run();
        }

        @Override
        public String toString() {
            return "StorageGrant[type=" + type + "]";
        }
    }

    /** "http://host:8333/x" / "host:8333" → "host:8333"（与 k8s-server 适配器的规整规则一致）。 */
    private static String hostPort(String endpoint) {
        String s = endpoint == null ? "" : endpoint.trim();
        int scheme = s.indexOf("://");
        if (scheme >= 0) {
            s = s.substring(scheme + 3);
        }
        int slash = s.indexOf('/');
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        return s;
    }

    /** "20Gi" / "512Mi" → 字节（桶配额要 long）；识别不了返回 0（= 不限）。 */
    private static long quantityBytes(String quantity) {
        if (isBlank(quantity)) {
            return 0;
        }
        String s = quantity.trim();
        long mul = 1;
        if (s.endsWith("Gi")) {
            mul = 1024L * 1024 * 1024;
            s = s.substring(0, s.length() - 2);
        } else if (s.endsWith("Mi")) {
            mul = 1024L * 1024;
            s = s.substring(0, s.length() - 2);
        } else if (s.endsWith("Ki")) {
            mul = 1024L;
            s = s.substring(0, s.length() - 2);
        }
        try {
            return (long) (Double.parseDouble(s.trim()) * mul);
        } catch (NumberFormatException e) {
            // 数值格式不合法时按零处理，调用方无法据此区分输入为零和解析失败。
            return 0;
        }
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
