package com.coding.k8sserver.configs;

import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfigBuilder;
import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.Map;

@Component
@ConfigurationProperties("platform.gpu.admission")
@Getter
@Setter
public class GpuQuotaWebhookProperties {
    private int httpsPort = 8443;
    private String tlsCertFile = "";
    private String tlsKeyFile = "";
    private String caBundle = "";
    private String caFile = "";
    private String baseUrl = "";
    /** Only this cluster can refer to the platform's local Service. */
    private String serviceClusterId = "";
    private String serviceNamespace = "";
    private String serviceName = "k8s-server";
    private int servicePort = 443;
    /** Exact cluster ID -> comma-separated, dedicated source addresses as seen by Tomcat. */
    private Map<String, String> sourceIps = Map.of();

    public boolean hasTlsFiles() {
        if (tlsCertFile.isBlank() != tlsKeyFile.isBlank())
            throw new IllegalStateException("GPU 准入服务端证书和私钥必须同时配置");
        return !tlsCertFile.isBlank();
    }

    public boolean localService(String cluster) {
        return !serviceClusterId.isBlank() && serviceClusterId.equals(cluster);
    }

    public WebhookClientConfig clientConfig(String cluster) {
        if (cluster == null || !cluster.matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalStateException("GPU 准入集群 ID 无效");
        if (!hasTlsFiles()) throw new IllegalStateException("请在 k8s-server 配置 GPU 准入 HTTPS 服务端证书和私钥");
        String path = "/admission/gpu/" + cluster;
        var builder = new WebhookClientConfigBuilder().withCaBundle(serverCa());
        if (localService(cluster)) {
            if (serviceName.isBlank() || serviceNamespace.isBlank() || servicePort < 1 || servicePort > 65535)
                throw new IllegalStateException("请核对 GPU 准入 Service 名称、命名空间和端口");
            return builder.withNewService().withName(serviceName).withNamespace(serviceNamespace)
                    .withPort(servicePort).withPath(path).endService().build();
        }
        URI base = URI.create(baseUrl);
        if (!"https".equalsIgnoreCase(base.getScheme()) || base.getHost() == null || base.getUserInfo() != null
                || base.getQuery() != null || base.getFragment() != null || base.getPort() == 0 || base.getPort() > 65535
                || !(base.getPath().isEmpty() || "/".equals(base.getPath()))) {
            throw new IllegalStateException("GPU 准入地址须为 HTTPS，示例 https://gpu.example.org:8443");
        }
        return builder.withUrl("https://" + base.getRawAuthority() + path).build();
    }

    private String serverCa() {
        if (!caBundle.isBlank()) return caBundle.strip();
        if (caFile.isBlank()) return null; // Use the API server's system trust roots.
        try {
            byte[] bytes = Files.readAllBytes(Path.of(caFile));
            if (bytes.length == 0) throw new IllegalStateException("GPU 准入 CA 文件为空");
            return Base64.getEncoder().encodeToString(bytes);
        } catch (IOException e) {
            throw new IllegalStateException("无法读取 GPU 准入服务端 CA 文件", e);
        }
    }
}
