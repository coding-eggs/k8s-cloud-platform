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
    /** 共享策略核验最长有效期，超期后拒绝回调。 */
    private int policyMaxAgeSeconds = 180;
    /** Public CA for the API server to verify the HTTPS endpoint. */
    private String caBundle = "";
    private String caFile = "";
    private String baseUrl = "";
    /** Only this cluster can refer to the platform's local Service. */
    private String serviceClusterId = "";
    private String serviceNamespace = "";
    private String serviceName = "k8s-server";
    private int servicePort = 443;
    /** 网关的 HTTP 后端。0 表示使用应用已发布路由中的 Service 端口。 */
    private int backendPort;
    public String backendNamespace() { return serviceNamespace.isBlank() ? "platform-system" : serviceNamespace; }

    /** 显式配置了旧直连入口时继续使用原有来源校验，不能因参数错误退回其他模式。 */
    public boolean useGateway(String cluster) {
        return !localService(cluster) && baseUrl.isBlank() && !sourceIps.containsKey(cluster);
    }

    public WebhookClientConfig gatewayConfig(String hostname, int port, String binding) {
        return new WebhookClientConfigBuilder().withCaBundle(serverCa())
                .withUrl("https://" + hostname + ":" + port + "/admission/gpu/" + binding).build();
    }
    /** Exact cluster ID -> comma-separated, dedicated source addresses as seen by Tomcat. */
    private Map<String, String> sourceIps = Map.of();

    public boolean localService(String cluster) {
        return !serviceClusterId.isBlank() && serviceClusterId.equals(cluster);
    }

    /** Validate the endpoint used by the API server without reading the CA on each callback. */
    public boolean hasEndpoint(String cluster) {
        if (cluster == null || !cluster.matches("[A-Za-z0-9_-]{1,128}")) return false;
        if (localService(cluster)) {
            return !serviceName.isBlank() && !serviceNamespace.isBlank() && servicePort >= 1 && servicePort <= 65535;
        }
        if (baseUrl.isBlank()) return false;
        try {
            URI base = URI.create(baseUrl);
            return "https".equalsIgnoreCase(base.getScheme()) && base.getHost() != null && base.getUserInfo() == null
                    && base.getQuery() == null && base.getFragment() == null && base.getPort() != 0 && base.getPort() <= 65535
                    && (base.getRawPath().isEmpty() || "/".equals(base.getRawPath()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public WebhookClientConfig clientConfig(String cluster) {
        if (!hasEndpoint(cluster)) {
            throw new IllegalStateException(localService(cluster)
                    ? "请核对 GPU 准入 HTTPS 入口的 Service 名称、命名空间和端口"
                    : "请核对 GPU 准入集群 ID 和 HTTPS 入口地址，例如 https://gpu.example.org");
        }
        String path = "/admission/gpu/" + cluster;
        var builder = new WebhookClientConfigBuilder().withCaBundle(serverCa());
        if (localService(cluster)) {
            return builder.withNewService().withName(serviceName).withNamespace(serviceNamespace)
                    .withPort(servicePort).withPath(path).endService().build();
        }
        return builder.withUrl("https://" + URI.create(baseUrl).getRawAuthority() + path).build();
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
