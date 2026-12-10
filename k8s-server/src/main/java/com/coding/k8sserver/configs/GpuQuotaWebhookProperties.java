package com.coding.k8sserver.configs;

import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;

@Component
@ConfigurationProperties("platform.gpu.admission")
@Getter
@Setter
public class GpuQuotaWebhookProperties {
    private String baseUrl = "";
    /** Base64-encoded PEM bundle for the webhook server certificate, or empty for system roots. */
    private String caBundle = "";
    /** Exact cluster ID -> comma-separated SHA-256 pins, including both generations during rotation. */
    private Map<String, String> clientSha256 = Map.of();

    public String url(String cluster) {
        if (pins(cluster).isEmpty()) throw new IllegalStateException("集群缺少唯一、有效的准入客户端证书 SHA-256 指纹");
        URI base = URI.create(baseUrl);
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null) {
            throw new IllegalStateException("GPU 准入地址须使用有效的 HTTPS 地址");
        }
        return base.toASCIIString().replaceAll("/+$", "") + "/admission/gpu/" + cluster;
    }

    public boolean authenticates(String cluster, X509Certificate certificate) {
        var expected = pins(cluster);
        if (expected.isEmpty() || certificate == null) return false;
        try {
            certificate.checkValidity();
            byte[] actual = MessageDigest.getInstance("SHA-256").digest(certificate.getEncoded());
            return expected.stream().anyMatch(pin -> MessageDigest.isEqual(HexFormat.of().parseHex(pin), actual));
        } catch (java.security.GeneralSecurityException invalidCertificate) {
            return false;
        }
    }

    private List<String> pins(String cluster) {
        if (cluster == null || !cluster.matches("[A-Za-z0-9_-]{1,128}")) return List.of();
        var expected = splitPins(clientSha256.get(cluster));
        if (expected.isEmpty() || expected.stream().anyMatch(p -> !p.matches("[a-f0-9]{64}"))) return List.of();
        boolean shared = clientSha256.entrySet().stream().filter(e -> !cluster.equals(e.getKey()))
                .flatMap(e -> splitPins(e.getValue()).stream()).anyMatch(expected::contains);
        return shared ? List.of() : expected;
    }

    private static List<String> splitPins(String input) {
        return input == null ? List.of() : Arrays.stream(input.split(",", -1))
                .map(GpuQuotaWebhookProperties::normalized).distinct().toList();
    }

    private static String normalized(String pin) {
        return pin == null ? "" : pin.trim().replace(":", "").toLowerCase(Locale.ROOT);
    }
}
