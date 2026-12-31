package com.coding.k8sserver.services;

import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ManagedResourceGuard;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static com.coding.common.models.app.AppDependencySecretRequestDTO.mirrorSecretName;
import static com.coding.common.models.k8s.dto.SecretDTO.PURPOSE_REFERENCE;
import static com.coding.common.models.k8s.dto.SecretDTO.PURPOSE_USER_PULL;
import static com.coding.common.models.k8s.dto.SecretDTO.PURPOSE_USER_TLS;

/** 根据实际对象和台账判断用途。Scope 只在一次查询或一次提交内复用。 */
@Component
@RequiredArgsConstructor
public class BusinessCredentials {
    private static final String BOOTSTRAP_TOKEN_TYPE = "bootstrap.kubernetes.io/token";
    private static final Set<String> BUSINESS_TYPES = Set.of("Opaque", "kubernetes.io/basic-auth", "kubernetes.io/ssh-auth");
    private static final Set<String> REGISTRY_TYPES = Set.of("kubernetes.io/dockerconfigjson", "kubernetes.io/dockercfg");
    private final KubernetesClientFactory clients;
    private final CertificateIssuers issuers;
    private final CertificateAccess certificates;
    private final PlatformMiddlewareInstanceMapper instances;
    private final PlatformAppDependencyMapper dependencies;
    private final ManagedResourceGuard managed;
    private final PlatformTenantNamespaceMapper allocations;
    private final JsonMapper json;
    private final RestrictedResourceAccess restricted;

    /** 工作负载引用 Secret 的方式，决定允许使用的凭据类型和数据键。 */
    public enum Use {
        /** 供工作负载拉取镜像，只允许使用判定为镜像拉取用途的 Secret。 */
        PULL,
        /** 将凭据作为文件挂载。托管证书仅允许此用途，整组挂载依赖凭据时须核对全部键。 */
        FILE,
        /** 将凭据注入环境变量。按键引用依赖凭据时，所选键必须存在且属于允许的连接键。 */
        ENV
    }

    /** 确定业务资源操作可用的凭据范围。 */
    public Scope scope(String cluster, AppExecutionContext app) {
        return new Scope(cluster, app, app == null ? null : app.tenantId());
    }

    /** 按命名空间确定可用的业务凭据。 */
    public Scope namespaceScope(String cluster, String tenant) {
        return new Scope(cluster, null, tenant);
    }

    static CloudPlatformException deny(String message) {
        return new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, message);
    }

    /** 跨空间预览与实际复制使用同一份连接键清单，运维字段只保留在来源 Secret。 */
    public static Map<String, String> mirrorData(Secret source, Set<String> keys, String sourceName) {
        if (keys == null || keys.isEmpty()) {
            throw deny("依赖凭据 " + sourceName + " 没有可复制的连接键");
        }
        LinkedHashMap<String, String> data = new LinkedHashMap<String, String>();
        for (String key : keys) {
            if (source.getData() == null || !source.getData().containsKey(key)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "依赖凭据 " + sourceName + " 缺少连接键 " + key);
            }
            data.put(key, source.getData().get(key));
        }
        return data;
    }

    /**
     * 按命名空间与名称定位凭据。
     *
     * @param namespace 命名空间名称
     * @param name 凭据名称
     */
    private record Key(String namespace, String name) {}
    /**
     * 关联允许使用的来源凭据信息。
     *
     * @param sourceNamespace 凭据来源命名空间
     * @param sourceName 源凭据名称
     * @param targetName 目标凭据名称
     */
    private record Grant(String sourceNamespace, String sourceName, String targetName) {}

    /** 业务应用访问凭据时所需的集群与租户范围。 */
    @RequiredArgsConstructor
    public final class Scope {
        private final String cluster;
        private final AppExecutionContext app;
        private final String tenant;
        private final Map<String, Map<String,String>> certificateNames = new HashMap<>();
        private final Map<String, Set<String>> signingKeys = new HashMap<>();
        private final Map<Key, String> checked = new HashMap<>();
        private Map<Key, PlatformMiddlewareInstance> middleware;
        private final Map<Key, Set<String>> connectionKeys = new HashMap<>();
        private final Map<String, Boolean> verified = new HashMap<>();
        private Set<Grant> grants;
        private boolean preview;
        // 只在当前操作首次出现受限卷或对外地址时复核身份，预览与实际写入各自创建 Scope。
        private final BooleanSupplier canManage = BusinessResourcePolicy.forOperation(restricted);
        private final Map<Key, Set<String>> available = new HashMap<>();

        /** 复核当前操作者对受限资源的权限，保留既有租户和命名空间边界。 */
        boolean canManageRestrictedResources() {
            return canManage.getAsBoolean();
        }

        /**
         * 将当前凭据校验范围切换为预览模式。跨命名空间的应用依赖副本尚未创建时，可按授权只读核对源 Secret。
         * 预览不会创建凭据副本。
         *
         * @return 已开启预览模式的当前校验范围
         */
        public Scope preview() {
            preview = true;
            return this;
        }

        private Map<Key, PlatformMiddlewareInstance> middleware() {
            if (middleware != null) {
                return middleware;
            }
            middleware = new HashMap<>();
            for (PlatformMiddlewareInstance row : instances.selectByCluster(cluster, null)) {
                // 同一实例按两种命名规则登记凭据，重名时沿用首条记录。
                indexCredential(row, false);
                indexCredential(row, true);
            }
            return middleware;
        }

        /** 只登记当前产品支持的凭据名，命名空间参与匹配。 */
        private void indexCredential(PlatformMiddlewareInstance row, boolean auth) {
            String name = AppDependencySecretRequestDTO.credentialName(row.getCode(), row.getName(), auth);
            if (name != null) {
                middleware.putIfAbsent(new Key(row.getNamespace(), name), row);
            }
        }

        private boolean current(PlatformMiddlewareInstance row) {
            if (row.getAllocationId() == null || row.getTenantId() == null
                    || tenant != null && !tenant.equals(row.getTenantId())) {
                return false;
            }
            if (app != null && app.namespace().equals(row.getNamespace())) {
                return row.getAllocationId().equals(app.allocationId()); // AppTargetGuard 已核对目标 UID
            }
            return verified.computeIfAbsent(row.getAllocationId(), id -> {
                PlatformTenantNamespace binding =
                        allocations.selectByTenantClusterNs(row.getTenantId(), cluster, row.getNamespace());
                if (binding == null || !id.equals(binding.getId()) || binding.getNamespaceUid() == null) {
                    return false;
                }
                Namespace ns = clients.getAdminClient(cluster).namespaces().withName(row.getNamespace()).get();
                return ns != null && ns.getMetadata().getDeletionTimestamp() == null
                        && binding.getNamespaceUid().equals(ns.getMetadata().getUid());
            });
        }

        private Set<String> keys(Key key, PlatformMiddlewareInstance row) {
            boolean auth = "milvus".equals(row.getCode()) && row.getSpecJson() != null && !row.getSpecJson().isBlank()
                    && json.readTree(row.getSpecJson()).path("authEnabled").asBoolean(false);
            if (!key.name.equals(AppDependencySecretRequestDTO.credentialName(row.getCode(), row.getName(), auth))) {
                return Set.of();
            }
            return AppDependencySecretRequestDTO.credentialKeys(row.getCode(), auth);
        }

        private Set<Grant> grants() {
            if (grants != null) {
                return grants;
            }
            grants = new HashSet<>();
            if (app == null) {
                return grants;
            }
            List<PlatformAppDependency> deps = dependencies.selectByApp(app.appId());
            middleware().forEach((key, row) -> {
                if (!app.tenantId().equals(row.getTenantId())) {
                    return;
                }
                for (PlatformAppDependency dep : deps) {
                    if (!"MIDDLEWARE".equals(dep.getType()) || !row.getId().equals(dep.getInstanceId())) {
                        continue;
                    }
                    String target = key.namespace.equals(app.namespace()) ? key.name
                            : mirrorSecretName(app.appId(), dep.getDepKey(), key.name);
                    // 只授予当前实例仍允许的连接键，跨空间时按副本名称登记。
                    Set<String> allowed = keys(key, row);
                    if (!allowed.isEmpty() && current(row)) {
                        grants.add(new Grant(key.namespace, key.name, target));
                        connectionKeys.put(new Key(app.namespace(), target), allowed);
                    }
                }
            });
            return grants;
        }

        private Map<String,String> allowedCertificates(String namespace) {
            CertificateAccess.Scope target = certificates.target(cluster, namespace, tenant);
            HashMap<String, String> names = new HashMap<String,String>();
            for (GenericKubernetesResource cert : CertificateManagement.list(target)) {
                if (Boolean.TRUE.equals(cert.get("spec", "isCA")) || cert.getMetadata().getDeletionTimestamp() != null) {
                    continue;
                }
                if (target.tenant() && CertificateManagement.tenantIssued(cert)
                        && !CertificateManagement.owned(target, cert)) {
                    continue;
                }
                names.put(cert.get("spec", "secretName"), cert.getMetadata().getName());
            }
            return names;
        }

        /**
         * 兼容旧业务空间里误选引导令牌类型的 API Key。只看元数据和键名，带有引导令牌特征的整份对象均不开放。
         * 只接受集群已保存的数据，不将创建或编辑表单的 stringData 当作业务键。
         */
        private static boolean existingBusinessKey(Secret secret) {
            ObjectMeta meta = secret.getMetadata();
            if ("kube-system".equals(meta.getNamespace()) || meta.getName().startsWith("bootstrap-token-")
                    || secret.getData() == null || secret.getData().isEmpty()
                    || (secret.getStringData() != null && !secret.getStringData().isEmpty())) {
                return false;
            }
            // 保留键与业务键混用时也不能按键绕过检查。
            return secret.getData().keySet().stream().noneMatch(key -> "token-id".equals(key)
                    || "token-secret".equals(key) || "auth-extra-groups".equals(key) || key.startsWith("usage-bootstrap-"));
        }

        /** 根据真实对象的归属和用途判定可用范围，只有排除受保护凭据后才按自建 Secret 处理。 */
        public String purpose(Secret secret) {
            ObjectMeta meta = secret.getMetadata();
            if (meta == null || meta.getNamespace() == null || meta.getNamespace().isBlank()
                    || meta.getName() == null || meta.getName().isBlank()) {
                return "BLOCKED";
            }
            String ns = meta.getNamespace(), name = meta.getName();
            Map<String, String> labels = meta.getLabels() == null ? Map.of() : meta.getLabels();
            String owner = labels.get("platform.coding/managed-by");
            String type = Objects.requireNonNullElse(secret.getType(), "Opaque");
            // 系统令牌和 Helm 发布记录即使没有托管标签也不向业务容器开放。
            if ("kubernetes.io/service-account-token".equals(type) || "helm.sh/release.v1".equals(type)
                    || BOOTSTRAP_TOKEN_TYPE.equals(type) && !existingBusinessKey(secret)) {
                return "BLOCKED";
            }
            // 签发密钥可能使用任意类型，先按签发者和 CA 证书的真实引用排除。
            if (labels.containsKey("platform.coding/bootstrap-ca")
                    || signingKeys.computeIfAbsent(ns, n -> issuers.signingKeys(clients.getAdminClient(cluster), n)).contains(name)) {
                return "BLOCKED";
            }
            // 旧的下发对象可能只保留约定名称。
            if ("platform-registry-pull".equals(name)) {
                return REGISTRY_TYPES.contains(type) ? "PULL" : "BLOCKED";
            }
            String application = labels.get("platform.coding/app");
            if (application != null && (app == null || !app.appId().equals(application))) {
                return "BLOCKED";
            }
            // 依赖副本和中间件账号先核对绑定，不能通过替换类型获得普通业务凭据的引用范围。
            Key key = new Key(ns, name);
            if ("app-dependency-secret".equals(owner)) {
                return BUSINESS_TYPES.contains(type) ? mirrorPurpose(meta) : "BLOCKED";
            }
            PlatformMiddlewareInstance row = middleware().get(key);
            if (row != null) {
                return BUSINESS_TYPES.contains(type) ? middlewarePurpose(key, row) : "BLOCKED";
            }
            // 外部 cert-manager 签发的证书也可能只有证书关联注解，不能当作自建 TLS。
            String certificate = meta.getAnnotations() == null ? null : meta.getAnnotations().get("cert-manager.io/certificate-name");
            if ("cert-manager".equals(owner) || certificate != null) {
                return issuedPurpose(key, type, certificate);
            }
            // 平台下发和控制器持有的仓库凭据仍可拉取镜像，但不允许把其内容注入业务容器。
            if (KubernetesClientFactory.MANAGED_BY_VALUE.equals(labels.get(KubernetesClientFactory.MANAGED_BY_LABEL))
                    || managed.managedBy(labels, meta.getAnnotations(), null) != null
                    || (meta.getOwnerReferences() != null && !meta.getOwnerReferences().isEmpty())) {
                return REGISTRY_TYPES.contains(type) ? "PULL" : "BLOCKED";
            }
            return userPurpose(type);
        }

        /** 依赖副本必须与当前应用和授权来源同时匹配。 */
        private String mirrorPurpose(ObjectMeta meta) {
            if (app == null || !app.appId().equals(meta.getLabels().get("platform.coding/app-id"))
                    || !app.namespace().equals(meta.getNamespace()) || meta.getAnnotations() == null) {
                return "BLOCKED";
            }
            String source = meta.getAnnotations().get("platform.coding/dependency-source");
            // 同时按目标名称和来源路径匹配，不能复用其他应用的副本。
            return grants().stream().anyMatch(g -> meta.getName().equals(g.targetName)
                    && (g.sourceNamespace + "/" + g.sourceName).equals(source)) ? "DEPENDENCY" : "BLOCKED";
        }

        /** 仅保留归属有效的实例连接键，后续按每个引用位置校验。 */
        private String middlewarePurpose(Key key, PlatformMiddlewareInstance row) {
            Set<String> allowed = keys(key, row);
            if (allowed.isEmpty() || !current(row)) {
                return "BLOCKED";
            }
            connectionKeys.put(key, allowed);
            return "DEPENDENCY";
        }

        /** 受管 TLS Secret 必须对应当前可用的叶子证书。 */
        private String issuedPurpose(Key key, String type, String certificate) {
            if (!"kubernetes.io/tls".equals(type) || certificate == null || certificate.isBlank()) {
                return "BLOCKED";
            }
            // 按命名空间复用当前请求的证书清单，逐个核对 Secret 到 Certificate 的关联。
            String expected = certificateNames.computeIfAbsent(key.namespace, this::allowedCertificates).get(key.name);
            return certificate.equals(expected) ? "TLS" : "BLOCKED";
        }

        /** 自建凭据均可注入和挂载，类型仅区分额外用途以及是否支持通用表单维护。 */
        private static String userPurpose(String type) {
            if (REGISTRY_TYPES.contains(type)) {
                return PURPOSE_USER_PULL;
            }
            if ("kubernetes.io/tls".equals(type)) {
                return PURPOSE_USER_TLS;
            }
            return BUSINESS_TYPES.contains(type) ? "GENERAL" : PURPOSE_REFERENCE;
        }

        /**
         * 核对依赖凭据的来源、用途、删除状态及目标授权。
         *
         * @param source 从来源命名空间读取的依赖凭据 Secret
         * @param namespace 来源 Secret 所在的命名空间
         * @param name 授权记录中的来源 Secret 名称
         * @param target 依赖授权中允许写入的目标 Secret 名称
         */
        public void requireSource(Secret source, String namespace, String name, String target) {
            // 使用来源凭据前核对对象身份和删除状态，避免引用已失效的来源。
            if (source.getMetadata() == null || source.getMetadata().getDeletionTimestamp() != null
                    || !"DEPENDENCY".equals(purpose(source)) || !name.equals(source.getMetadata().getName())
                    || !namespace.equals(source.getMetadata().getNamespace())
                    || !grants().contains(new Grant(namespace, name, target))) {
                throw deny("中间件凭据与当前应用的依赖绑定不匹配，请核对实例和命名空间");
            }
        }

        /**
         * 核对业务凭据的使用范围。
         *
         * @param client 访问目标集群的客户端
         * @param ns 被引用的 Secret 所在命名空间
         * @param name 被引用的 Secret 名称
         * @param use 凭据用途，区分文件挂载、环境变量和镜像拉取
         * @param field 发起引用的配置字段，用于定位校验错误
         */
        public void require(KubernetesClient client, String ns, String name, Use use, String field) {
            require(client, ns, name, use, field, null);
        }

        /**
         * 核对业务凭据的使用范围。
         *
         * @param client 访问目标集群的客户端
         * @param ns 被引用的 Secret 所在命名空间
         * @param name 被引用的 Secret 名称
         * @param use 凭据用途，区分文件挂载、环境变量和镜像拉取
         * @param field 发起引用的配置字段，用于定位校验错误
         * @param secretKey 指定引用的 Secret 数据键，传 {@code null} 时按未指定键的方式校验用途
         */
        public void require(KubernetesClient client, String ns, String name, Use use, String field, String secretKey) {
            if (name == null || name.isBlank()) {
                throw deny(field + " 缺少 Secret 名称");
            }
            String purpose = checked.computeIfAbsent(new Key(ns, name), key -> {
                Secret live = client.secrets().inNamespace(ns).withName(name).get();
                // 首次发布前，跨空间副本可能尚未创建。只读核实来源，不在预览中创建副本。
                Grant mirror = null;
                if (preview && app != null && name.startsWith("mwdep-")) {
                    mirror = grants().stream().filter(g -> name.equals(g.targetName) && !ns.equals(g.sourceNamespace))
                            .findFirst().orElse(null);
                }
                if (mirror != null) {
                    if (live != null && !"DEPENDENCY".equals(purpose(live))) {
                        throw deny(field + " 依赖凭据与已有 Secret 重名：" + name);
                    }
                    Secret source = clients.getAdminClient(cluster).secrets().inNamespace(mirror.sourceNamespace)
                            .withName(mirror.sourceName).get();
                    if (source == null) {
                        throw deny(field + " 找不到依赖凭据 " + mirror.sourceName);
                    }
                    // 来源必须与授权匹配，预览只登记可复制的连接键。
                    requireSource(source, mirror.sourceNamespace, mirror.sourceName, name);
                    available.put(key, mirrorData(source, connectionKeys.get(key),
                            mirror.sourceNamespace + "/" + mirror.sourceName).keySet());
                    return "DEPENDENCY";
                }
                if (live == null || live.getMetadata() == null || live.getMetadata().getDeletionTimestamp() != null) {
                    throw deny(field + " 引用的 Secret 不存在或正在删除，请先创建或重新选择");
                }
                available.put(key, live.getData() == null ? Set.of() : live.getData().keySet());
                String result = purpose(live);
                if ("BLOCKED".equals(result) && BOOTSTRAP_TOKEN_TYPE.equals(live.getType())) {
                    throw deny(field + " 不能引用受保护的 Secret " + name
                            + "。集群引导令牌不能用于业务，业务 API Key 请使用 Opaque 类型的 Secret");
                }
                if (app != null && "DEPENDENCY".equals(result) && middleware().containsKey(key)
                        && !grants().contains(new Grant(ns, name, name))) {
                    return "BLOCKED";
                }
                return result;
            });
            boolean allowed = switch (purpose) {
                case "GENERAL", PURPOSE_USER_TLS, PURPOSE_REFERENCE -> use == Use.FILE || use == Use.ENV;
                case PURPOSE_USER_PULL -> use == Use.FILE || use == Use.ENV || use == Use.PULL;
                case "DEPENDENCY" -> {
                    Key key = new Key(ns, name);
                    Set<String> allowedKeys = connectionKeys.getOrDefault(key, Set.of());
                    // 只含连接键的凭据可整组使用。混有运维键的 Secret 必须明确指定连接键。
                    yield use != Use.PULL && (secretKey == null
                            ? !allowedKeys.isEmpty() && allowedKeys.containsAll(available.get(key))
                            : use == Use.ENV && allowedKeys.contains(secretKey));
                }
                case "TLS" -> use == Use.FILE;
                case "PULL" -> use == Use.PULL;
                default -> false;
            };
            if (allowed && secretKey != null && ("DEPENDENCY".equals(purpose) || PURPOSE_REFERENCE.equals(purpose))
                    && !available.get(new Key(ns, name)).contains(secretKey)) {
                throw deny(field + " 引用的 Secret " + name + " 缺少键 " + secretKey);
            }
            if (!allowed && "PULL".equals(purpose)) {
                throw deny(field + " 引用的 Secret " + name + " 仅用于拉取镜像，请选择自建的业务凭据");
            }
            if (!allowed && "TLS".equals(purpose)) {
                throw deny(field + " 引用的托管证书 " + name + " 只能以文件形式挂载到容器");
            }
            if (!allowed && "DEPENDENCY".equals(purpose)) {
                throw deny(field + " 请通过环境变量按键引用中间件连接凭据，可用键为 "
                        + String.join("、", connectionKeys.getOrDefault(new Key(ns, name), Set.of())));
            }
            if (!allowed) {
                throw deny(field + " 不能使用 Secret " + name + "，请核对凭据用途和应用依赖绑定");
            }
        }
    }
}
