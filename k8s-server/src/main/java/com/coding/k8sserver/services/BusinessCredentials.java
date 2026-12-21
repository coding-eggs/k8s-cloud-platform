package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ManagedResourceGuard;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import static com.coding.common.models.app.AppDependencySecretRequestDTO.mirrorSecretName;

/** 根据实际对象和台账判断用途。Scope 只在一次查询或一次提交内复用。 */
@Component
@RequiredArgsConstructor
public class BusinessCredentials {
    private final KubernetesClientFactory clients;
    private final CertificateIssuers issuers;
    private final CertificateAccess certificates;
    private final PlatformMiddlewareInstanceMapper instances;
    private final PlatformAppDependencyMapper dependencies;
    private final ManagedResourceGuard managed;

    public enum Use { PULL, FILE, ENV }

    public Scope scope(String cluster, AppExecutionContext app) {
        return new Scope(cluster, app, app == null ? null : app.tenantId());
    }

    public Scope namespaceScope(String cluster, String tenant) {
        return new Scope(cluster, null, tenant);
    }

    static CloudPlatformException deny(String message) {
        return new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE, message);
    }

    public static boolean businessAccount(String code) {
        // 当前连接配置为 MySQL root、ES elastic、Milvus root 或对象存储密钥、RabbitMQ 默认管理账号。
        return "postgresql".equals(code) || "redis".equals(code);
    }

    private record Key(String namespace, String name) {}
    private record Grant(String sourceNamespace, String sourceName, String targetName) {}

    @RequiredArgsConstructor
    public final class Scope {
        private final String cluster;
        private final AppExecutionContext app;
        private final String tenant;
        private final Map<String, Map<String,String>> certificateNames = new HashMap<>();
        private final Map<String, Set<String>> signingKeys = new HashMap<>();
        private final Map<Key, String> checked = new HashMap<>();
        private Map<Key, PlatformMiddlewareInstance> middleware;
        private Set<Grant> grants;

        private Map<Key, PlatformMiddlewareInstance> middleware() {
            if (middleware == null) {
                middleware = new HashMap<>();
                for (var row : instances.selectByCluster(cluster, null)) {
                    for (boolean auth : List.of(false, true)) {
                        String name = AppDependencySecretRequestDTO.credentialName(row.getCode(), row.getName(), auth);
                        if (name != null) middleware.put(new Key(row.getNamespace(), name), row);
                    }
                }
            }
            return middleware;
        }

        private Set<Grant> grants() {
            if (grants != null) return grants;
            grants = new HashSet<>();
            if (app == null) return grants;
            var deps = dependencies.selectByApp(app.appId());
            middleware().forEach((key, row) -> {
                if (!businessAccount(row.getCode()) || !app.tenantId().equals(row.getTenantId())) return;
                for (var dep : deps) {
                    if ("MIDDLEWARE".equals(dep.getType()) && row.getId().equals(dep.getInstanceId())) {
                        var target = key.namespace.equals(app.namespace()) ? key.name
                                : mirrorSecretName(app.appId(), dep.getDepKey(), key.name);
                        grants.add(new Grant(key.namespace, key.name, target));
                    }
                }
            });
            return grants;
        }

        private Map<String,String> allowedCertificates(String namespace) {
            var target = certificates.target(cluster, namespace, tenant);
            var names = new HashMap<String,String>();
            for (var cert : CertificateManagement.list(target)) {
                if (Boolean.TRUE.equals(cert.get("spec", "isCA")) || cert.getMetadata().getDeletionTimestamp() != null)
                    continue;
                if (target.tenant() && CertificateManagement.tenantIssued(cert)
                        && !CertificateManagement.owned(target, cert)) continue;
                names.put(cert.get("spec", "secretName"), cert.getMetadata().getName());
            }
            return names;
        }

        public String purpose(Secret secret) {
            var meta = secret.getMetadata();
            if (meta == null || meta.getNamespace() == null || meta.getName() == null) return "BLOCKED";
            String ns = meta.getNamespace(), name = meta.getName();
            var labels = meta.getLabels() == null ? Map.<String,String>of() : meta.getLabels();
            String owner = labels.get("platform.coding/managed-by");
            String type = Objects.requireNonNullElse(secret.getType(), "Opaque");
            if (labels.containsKey("platform.coding/bootstrap-ca")
                    || signingKeys.computeIfAbsent(ns, n -> issuers.signingKeys(clients.getAdminClient(cluster), n)).contains(name))
                return "BLOCKED";
            if (type.equals("kubernetes.io/dockerconfigjson") || type.equals("kubernetes.io/dockercfg")) return "PULL";
            if ("platform-registry-pull".equals(name)) return "BLOCKED";
            if ("kubernetes.io/tls".equals(type)) {
                if ("cert-manager".equals(owner)) {
                    var cert = certificateNames.computeIfAbsent(ns, this::allowedCertificates).get(name);
                    return cert != null && meta.getAnnotations() != null
                            && cert.equals(meta.getAnnotations().get("cert-manager.io/certificate-name")) ? "TLS" : "BLOCKED";
                }
                return managed.managedBy(labels, meta.getAnnotations(), null) == null ? "TLS" : "BLOCKED";
            }
            if (!Set.of("Opaque", "kubernetes.io/basic-auth", "kubernetes.io/ssh-auth").contains(type)) return "BLOCKED";
            if ("app-dependency-secret".equals(owner)) {
                if (app == null || !app.appId().equals(labels.get("platform.coding/app-id"))
                        || !app.namespace().equals(ns) || meta.getAnnotations() == null) return "BLOCKED";
                String source = meta.getAnnotations().get("platform.coding/dependency-source");
                return grants().stream().anyMatch(g -> name.equals(g.targetName)
                        && (g.sourceNamespace + "/" + g.sourceName).equals(source)) ? "DEPENDENCY" : "BLOCKED";
            }
            var row = middleware().get(new Key(ns, name));
            if (row != null) return businessAccount(row.getCode()) ? "DEPENDENCY" : "BLOCKED";
            if (name.startsWith("mwdep-") || name.startsWith("mw-")
                    || managed.managedBy(labels, meta.getAnnotations(), null) != null
                    || (meta.getOwnerReferences() != null && !meta.getOwnerReferences().isEmpty())) return "BLOCKED";
            String application = labels.get("platform.coding/app");
            if (application != null) return app != null && app.appId().equals(application) ? "GENERAL" : "BLOCKED";
            return "GENERAL";
        }

        public void requireSource(Secret source, String namespace, String name, String target) {
            if (!"DEPENDENCY".equals(purpose(source)) || !name.equals(source.getMetadata().getName())
                    || !namespace.equals(source.getMetadata().getNamespace())
                    || !grants().contains(new Grant(namespace, name, target)))
                throw deny("中间件凭据来源或用途不符，请使用该应用获准的业务账号");
        }

        public void require(KubernetesClient client, String ns, String name, Use use, String field) {
            if (name == null || name.isBlank()) throw deny(field + " 缺少 Secret 名称");
            String purpose = checked.computeIfAbsent(new Key(ns, name), key -> {
                var live = client.secrets().inNamespace(ns).withName(name).get();
                if (live == null || live.getMetadata() == null || live.getMetadata().getDeletionTimestamp() != null)
                    throw deny(field + " 引用的 Secret 不存在或正在删除，请先创建或重新选择");
                var result = purpose(live);
                if ("DEPENDENCY".equals(result) && middleware().containsKey(key)
                        && !grants().contains(new Grant(ns, name, name))) return "BLOCKED";
                return result;
            });
            boolean allowed = switch (purpose) {
                case "GENERAL", "DEPENDENCY" -> use == Use.FILE || use == Use.ENV;
                case "TLS" -> use == Use.FILE;
                case "PULL" -> use == Use.PULL;
                default -> false;
            };
            if (!allowed) throw deny(field + " 不能使用 Secret " + name + "，请检查凭据用途和应用授权，管理凭据请改用业务账号");
        }
    }
}
