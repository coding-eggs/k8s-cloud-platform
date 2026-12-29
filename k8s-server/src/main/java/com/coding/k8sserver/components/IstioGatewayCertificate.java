package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.springframework.boot.ssl.pem.PemContent;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.PrivateKey;
import java.security.Signature;
import java.security.cert.CertificateException;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static com.coding.common.models.app.AppGatewayHttps.SECRET_NAME;
import static com.coding.common.models.app.AppGatewayHttps.SECRET_NAMESPACE;

/** Istio 入口使用的服务端证书。复用已有 Secret 与导入专用 Secret 分开处理。 */
public final class IstioGatewayCertificate {
    private static final String MANAGED = "platform.coding/istio-gateway-tls";
    private static final String TLS_TYPE = "kubernetes.io/tls";
    // 仅接受完整证书链和一把未加密私钥，防止混贴 PEM 后把私钥写进公开的证书链。
    private static final Pattern CHAIN = Pattern.compile(
            "(?:-----BEGIN CERTIFICATE-----\\s++[A-Za-z0-9+/=\\r\\n]++-----END CERTIFICATE-----\\s*+)++");
    private static final Pattern KEY = Pattern.compile(
            "-----BEGIN ((?:RSA |EC )?PRIVATE KEY)-----\\s++[A-Za-z0-9+/=\\r\\n]++-----END \\1-----\\s*+");

    private IstioGatewayCertificate() {
    }

    /** 应用发布和组件复用时只验证公钥证书，不解码已有 Secret 的私钥。 */
    public static void verify(KubernetesClient client, AppGatewayHttps.Settings settings) {
        String name = settings.secretName();
        Secret secret = read(client, name);
        if (secret == null || secret.getMetadata() == null || secret.getMetadata().getDeletionTimestamp() != null
                || !SECRET_NAMESPACE.equals(secret.getMetadata().getNamespace()) || !name.equals(secret.getMetadata().getName())
                || !TLS_TYPE.equals(secret.getType()) || secret.getData() == null
                || blank(secret.getData().get("tls.crt")) || blank(secret.getData().get("tls.key"))) {
            throw invalid(name, "请管理员检查平台证书，需为包含 tls.crt 和 tls.key 的 kubernetes.io/tls Secret");
        }
        String crt;
        try {
            crt = new String(Base64.getDecoder().decode(secret.getData().get("tls.crt")), StandardCharsets.US_ASCII);
        } catch (IllegalArgumentException e) {
            throw invalid(name, "tls.crt 编码无效");
        }
        // 复用现有 Secret 时检查叶子证书的有效期、用途和域名，私钥仅检查是否存在。
        serverCertificate(settings, TlsSecretObjects.normalize(crt));
    }

    /** 仅组件管理员导入时使用。先完整验证，再写入专用 Secret，不接管外部证书。 */
    public static void configure(KubernetesClient client, AppGatewayHttps.Settings settings,
                                 String tlsCert, String tlsKey) {
        if (blank(tlsCert) && blank(tlsKey)) {
            verify(client, settings);
            return;
        }
        if (!SECRET_NAME.equals(settings.secretName())) {
            throw invalid(SECRET_NAME, "仅允许向此平台专用 Secret 导入证书");
        }
        if (blank(tlsCert) || blank(tlsKey)) {
            throw invalid(SECRET_NAME, "请同时提供 PEM 证书链和对应的私钥");
        }
        String crt = TlsSecretObjects.normalize(tlsCert);
        String key = TlsSecretObjects.normalize(tlsKey);
        // 先确认链首证书可用于当前网关域名，再核对它与待导入的私钥是否匹配。
        checkKeyPair(serverCertificate(settings, crt), key);
        Secret desired = TlsSecretObjects.build(SECRET_NAMESPACE, SECRET_NAME, crt, key);
        Secret existing = read(client, SECRET_NAME);
        if (existing == null) {
            desired.getMetadata().getLabels().put(MANAGED, "true");
        } else {
            // 只更新平台管理且可写的 TLS Secret，拒绝接管其他控制器管理的同名证书。
            checkOwnership(existing);
            // 保留服务端的 resourceVersion 和其他元数据，不强制覆盖并发修改。
            desired = new SecretBuilder(existing).withData(desired.getData()).build();
        }
        try {
            Resource<Secret> resource = client.secrets().inNamespace(SECRET_NAMESPACE).resource(desired);
            if (existing == null) {
                resource.create();
            } else {
                resource.lockResourceVersion().update();
            }
        } catch (RuntimeException e) {
            // 客户端或服务端错误可能回显请求体，不能把原异常或 cause 传出。
            if (e instanceof KubernetesClientException ex && ex.getCode() == 409) {
                throw invalid(SECRET_NAME, "证书已被其他操作修改，请刷新后重试");
            }
            throw invalid(SECRET_NAME, "写入失败，请检查命名空间和 Secret 写入权限");
        }
    }

    private static Secret read(KubernetesClient client, String name) {
        try {
            return client.secrets().inNamespace(SECRET_NAMESPACE).withName(name).get();
        } catch (RuntimeException e) {
            throw invalid(name, "读取失败，请检查命名空间和 Secret 读取权限");
        }
    }

    private static void checkOwnership(Secret existing) {
        ObjectMeta meta = existing.getMetadata();
        if (meta == null || !SECRET_NAMESPACE.equals(meta.getNamespace()) || !SECRET_NAME.equals(meta.getName())
                || !TLS_TYPE.equals(existing.getType()) || meta.getDeletionTimestamp() != null
                || Boolean.TRUE.equals(existing.getImmutable()) || blank(meta.getResourceVersion())
                || meta.getLabels() == null || !"true".equals(meta.getLabels().get(MANAGED))
                || meta.getOwnerReferences() != null && !meta.getOwnerReferences().isEmpty()
                || certManager(meta.getAnnotations()) || certManager(meta.getLabels())) {
            throw invalid(SECRET_NAME, "只允许更新由 Istio 组件导入的可写证书，不能覆盖其他组件或 cert-manager 的 Secret");
        }
    }

    private static boolean certManager(Map<String, String> metadata) {
        return metadata != null && metadata.keySet().stream().anyMatch(key -> key.startsWith("cert-manager.io/")
                || key.startsWith("acme.cert-manager.io/") || key.startsWith("certmanager.k8s.io/"));
    }

    private static X509Certificate serverCertificate(AppGatewayHttps.Settings settings, String crt) {
        String name = settings.secretName();
        if (!CHAIN.matcher(crt).matches()) {
            throw invalid(name, "tls.crt 需为完整的 PEM 证书链，服务端证书排在第一位");
        }
        try {
            X509Certificate leaf = PemContent.of(crt).getCertificates().getFirst();
            leaf.checkValidity();
            if (leaf.getBasicConstraints() >= 0) {
                throw invalid(name, "禁止使用 CA 签发密钥，请选择服务端叶子证书");
            }
            List<String> usages = leaf.getExtendedKeyUsage();
            boolean[] keys = leaf.getKeyUsage();
            // 已声明的 EKU 须接受 serverAuth 或 anyExtendedKeyUsage，密钥可签名、加密或协商。
            if ((usages != null && !usages.contains("1.3.6.1.5.5.7.3.1") && !usages.contains("2.5.29.37.0"))
                    || (keys != null && !keys[0] && !keys[2] && !keys[4])) {
                throw invalid(name, "证书用途不允许 TLS 服务端认证");
            }
            if (!matchesHostname(leaf, settings.hostname())) {
                throw invalid(name, "证书的 DNS SAN 未覆盖平台域名 " + settings.hostname());
            }
            return leaf;
        } catch (CertificateException | IllegalArgumentException | IllegalStateException e) {
            throw invalid(name, "tls.crt 无效或不在有效期内");
        }
    }

    private static boolean matchesHostname(X509Certificate cert, String hostname) throws CertificateException {
        Collection<List<?>> names = cert.getSubjectAlternativeNames();
        if (names == null) {
            return false;
        }
        int dot = hostname.indexOf('.');
        for (List<?> entry : names) {
            if (entry.size() < 2 || !Integer.valueOf(2).equals(entry.getFirst())
                    || !(entry.get(1) instanceof String dns)) {
                continue;
            }
            // *.example.com 只匹配一级子域名。
            if (hostname.equalsIgnoreCase(dns) || dot > 0 && dns.startsWith("*.")
                    && hostname.substring(dot).equalsIgnoreCase(dns.substring(1))) {
                return true;
            }
        }
        return false;
    }

    /** 检查证书和私钥的匹配关系。 */
    private static void checkKeyPair(X509Certificate leaf, String key) {
        if (!KEY.matcher(key).matches()) {
            throw invalid(SECRET_NAME, "请提供一把未加密的 PEM 私钥");
        }
        try {
            // Spring Boot 解析 PKCS#1 RSA、SEC1 EC 和 PKCS#8。用签名验签确认同一密钥对。
            PrivateKey privateKey = PemContent.of(key).getPrivateKey();
            Signature signature = Signature.getInstance(switch (leaf.getPublicKey().getAlgorithm()) {
                case "RSA" -> "SHA256withRSA";
                case "EC" -> "SHA256withECDSA";
                case "EdDSA", "Ed25519", "Ed448" -> leaf.getPublicKey().getAlgorithm();
                default -> throw new GeneralSecurityException();
            });
            byte[] challenge = "istio-gateway-key-check".getBytes(StandardCharsets.US_ASCII);
            signature.initSign(privateKey);
            signature.update(challenge);
            byte[] signed = signature.sign();
            signature.initVerify(leaf.getPublicKey());
            signature.update(challenge);
            if (signature.verify(signed)) {
                return;
            }
        } catch (GeneralSecurityException | RuntimeException ignored) {
            // 解析失败时不返回解析器消息，避免回显上传的密钥。
        }
        throw invalid(SECRET_NAME, "私钥格式无效或与服务端证书不匹配");
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static CloudPlatformException invalid(String name, String reason) {
        return new CloudPlatformException(EnumResponseType.ERROR,
                "网关 HTTPS Secret " + SECRET_NAMESPACE + "/" + name + "：" + reason);
    }
}
