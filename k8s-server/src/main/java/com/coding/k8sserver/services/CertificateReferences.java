package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Mountable;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Usage;
import com.coding.k8sserver.services.CertificateAccess.Scope;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.*;

import static com.coding.k8sserver.services.CertificateRules.invalid;

/** 挂载选项只提供叶子证书元数据，查询引用时由服务端把证书名解析为 Secret 名。 */
@Service
@RequiredArgsConstructor
public class CertificateReferences {
    private final CertificateUsageService usage;

    /**
     * 查询资源对证书的引用。
     *
     * @param scope 限定证书查询命名空间和资源归属的访问上下文
     * @param reader 按调用者权限查找引用目标 Secret 的资源所用的客户端
     * @param name 待查询引用关系的 Certificate 名称
     */
    public List<Usage> usages(Scope scope, KubernetesClient reader, String name) {
        CertificateRules.name(name);
        GenericKubernetesResource cert = scope.client().genericKubernetesResources(CertificateManagement.CERT)
                .inNamespace(scope.ns()).withName(name).get();
        if (cert == null || scope.tenant() && !CertificateManagement.owned(scope, cert)) {
            throw invalid("证书不存在或不属于当前租户分配");
        }
        String secretName = cert.get("spec", "secretName");
        CertificateRules.name(secretName);
        return usage.find(reader, scope.ns(), Set.of(secretName));
    }

    /**
     * 列出可供挂载的证书选项。
     *
     * @param scope 限定证书查询命名空间和资源归属的访问上下文
     * @param reader 按调用者权限读取同一命名空间 TLS Secret 的客户端
     */
    public List<Mountable> options(Scope scope, KubernetesClient reader) {
        // 控制器读取 Certificate，Secret 必须在调用方自身可读的同一命名空间内。
        List<GenericKubernetesResource> certs = CertificateManagement.list(scope);
        if (certs.isEmpty()) {
            return List.of();
        }
        HashMap<String, Secret> secrets = new HashMap<String,Secret>();
        for (Secret item : reader.secrets().inNamespace(scope.ns()).withField("type", "kubernetes.io/tls").list().getItems()) {
            ObjectMeta meta = item.getMetadata();
            if (meta != null && scope.ns().equals(meta.getNamespace()) && meta.getDeletionTimestamp() == null
                    && "kubernetes.io/tls".equals(item.getType())) {
                secrets.put(meta.getName(), item);
            }
        }

        List<Mountable> results = new ArrayList<>();
        for (GenericKubernetesResource cert : certs) {
            ObjectMeta meta = cert.getMetadata();
            if (!scope.ns().equals(meta.getNamespace()) || Boolean.TRUE.equals(cert.get("spec", "isCA"))) {
                continue;
            }
            Secret secret = secrets.get(cert.get("spec", "secretName"));
            // 尚无 Secret 时，只向有权查看该受管证书的命名空间展示等待状态。
            boolean own = CertificateManagement.owned(scope, cert);
            if (!own && secret == null) {
                continue;
            }
            if (!own && scope.tenant() && CertificateManagement.tenantIssued(cert)) {
                continue;
            }
            results.add(option(scope, cert, secret));
        }
        results.sort(Comparator.comparing(Mountable::ready).reversed().thenComparing(Mountable::name));
        return results;
    }

    private static Mountable option(Scope scope, GenericKubernetesResource cert, Secret secret) {
        Set<String> keys = new HashSet<>();
        if (secret != null && secret.getData() != null) {
            secret.getData().forEach((k, v) -> { if (v != null && !v.isBlank()) {
                keys.add(k);
            } });
        }
        ManagedTlsCertificate.Status status = CertificateManagement.status(scope, cert, keys);
        String reason = status.ready() ? null : status.message();
        if (secret != null && (secret.getMetadata().getAnnotations() == null || !status.name().equals(
                secret.getMetadata().getAnnotations().get("cert-manager.io/certificate-name")))) {
            reason = "Secret 未关联到该证书，请核对证书名称";
        }
        else if (status.ready() && !(keys.contains("tls.crt") && keys.contains("tls.key"))) {
            reason = "TLS Secret 缺少证书或私钥";
        }
        else if (status.ready()) {
            try {
                if (status.notAfter() == null || !Instant.parse(status.notAfter()).isAfter(Instant.now())) {
                    reason = "证书已过期或尚无有效期，请刷新签发状态";
                }
            } catch (DateTimeParseException ex) {
                reason = "无法确认到期时间，请检查证书状态";
            }
        }
        return new Mountable(status.name(), status.secretName(), status.issuerKind(), status.issuerName(),
                status.dnsNames(), status.ipAddresses(), reason == null,
                reason == null ? "已就绪" : reason, status.notAfter(), status.renewalTime(), status.hasCa());
    }
}
