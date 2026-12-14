package com.coding.k8sserver.configs;

import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.coyote.AbstractProtocol;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.Base64;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

class GpuQuotaHttpsIntegrationTest {
    private static final String CALLBACK = "/admission/gpu/west";

    @Test
    void isolatesTheOneWayTlsConnectorFromBusinessHttp(@TempDir Path dir) throws Exception {
        var settings = new GpuQuotaWebhookProperties();
        settings.setBaseUrl("https://127.0.0.1");
        settings.setHttpsPort(0);
        var clientTls = generateServerCertificate(dir, settings);
        var loopback = InetAddress.getByName("127.0.0.1");
        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(loopback);
        new GpuQuotaHttpsConfiguration().gpuAdmissionHttps(settings).customize(factory);
        var https = factory.getAdditionalConnectors().getFirst();
        ((AbstractProtocol<?>) https.getProtocolHandler()).setAddress(loopback);

        // 让所有路径都能命中 Servlet，只有连接器隔离规则才应返回 404。
        var server = factory.getWebServer(ctx -> ctx.addServlet("probe", new HttpServlet() {
            @Override
            protected void service(HttpServletRequest req, HttpServletResponse res) throws IOException {
                res.getWriter().print(req.isSecure() + ":" + req.getAttribute(GpuQuotaHttpsConfiguration.PEER_ADDRESS));
            }
        }).addMapping("/*"));
        try (var client = HttpClient.newBuilder().sslContext(clientTls).proxy(HttpClient.Builder.NO_PROXY)
                .version(HttpClient.Version.HTTP_1_1).connectTimeout(Duration.ofSeconds(5)).build()) {
            server.start();
            String business = "http://127.0.0.1:" + server.getPort();
            String admission = "https://127.0.0.1:" + https.getLocalPort();

            var reply = request(client, "POST", admission + CALLBACK);
            assertThat(reply.statusCode()).isEqualTo(200);
            assertThat(reply.body()).isEqualTo("true:127.0.0.1");
            assertThat(request(client, "GET", admission + CALLBACK).statusCode()).isEqualTo(404);
            assertThat(request(client, "POST", admission + "/business").statusCode()).isEqualTo(404);
            assertThat(request(client, "GET", admission + "/actuator/health").statusCode()).isEqualTo(404);
            assertThat(request(client, "POST", business + CALLBACK).statusCode()).isEqualTo(404);
            var ordinary = request(client, "GET", business + "/business");
            assertThat(ordinary.statusCode()).isEqualTo(200);
            assertThat(ordinary.body()).isEqualTo("false:null");
        } finally {
            server.stop();
            server.destroy();
        }
    }

    private static HttpResponse<String> request(HttpClient client, String method, String url)
            throws IOException, InterruptedException {
        var request = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                .header("X-Forwarded-Proto", "https").header("X-Forwarded-For", "192.0.2.33")
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    // 临时证书只包含回环地址。客户端校验服务器证书，不提供任何客户端密钥。
    private static SSLContext generateServerCertificate(Path dir, GpuQuotaWebhookProperties settings) throws Exception {
        Path store = dir.resolve("loopback.p12");
        String keytool = Path.of(System.getProperty("java.home"), "bin",
                File.separatorChar == '\\' ? "keytool.exe" : "keytool").toString();
        String password = "temporary";
        var process = new ProcessBuilder(keytool, "-genkeypair", "-alias", "server", "-dname", "CN=localhost",
                "-ext", "SAN=IP:127.0.0.1", "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
                "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", password, "-noprompt")
                .redirectErrorStream(true).start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            throw new IOException("keytool timed out");
        }
        assertThat(process.exitValue()).as("keytool: %s", new String(process.getInputStream().readAllBytes())).isZero();
        var keys = KeyStore.getInstance(store.toFile(), password.toCharArray());
        var certificate = keys.getCertificate("server");
        settings.setTlsCertFile(writePem(dir.resolve("tls.crt"), "CERTIFICATE", certificate.getEncoded()));
        settings.setTlsKeyFile(writePem(dir.resolve("tls.key"), "PRIVATE KEY",
                keys.getKey("server", password.toCharArray()).getEncoded()));

        var trust = KeyStore.getInstance("PKCS12");
        trust.load(null, null);
        trust.setCertificateEntry("server", certificate);
        var managers = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        managers.init(trust);
        var tls = SSLContext.getInstance("TLS");
        tls.init(new KeyManager[0], managers.getTrustManagers(), null);
        return tls;
    }

    private static String writePem(Path file, String type, byte[] bytes) throws IOException {
        String body = Base64.getMimeEncoder(64, new byte[] {'\n'}).encodeToString(bytes);
        return Files.writeString(file, "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n")
                .toAbsolutePath().toString();
    }
}
