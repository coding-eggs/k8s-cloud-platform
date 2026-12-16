package com.coding.k8sserver.configs;

import com.coding.k8sserver.controllers.cluster.GpuQuotaWebhookController;
import com.coding.k8sserver.services.GpuQuotaAdmissionService;
import com.coding.k8sserver.services.GpuQuotaWebhookSources;
import jakarta.servlet.http.HttpServlet;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.catalina.valves.RemoteIpValve;
import org.junit.jupiter.api.Test;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;

import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

class GpuQuotaWebhookHttpIntegrationTest {
    @Test
    void usesOnlyTheBusinessHttpConnectorAndChecksTheSocketPeer() throws Exception {
        var settings = new GpuQuotaWebhookProperties();
        settings.setBaseUrl("https://gpu.example.org");
        settings.setSourceIps(Map.of("west", "127.0.0.1", "east", "192.0.2.10"));
        var admission = mock(GpuQuotaAdmissionService.class);
        var controller = new GpuQuotaWebhookController(new GpuQuotaWebhookSources(settings, null), admission);

        var factory = new TomcatServletWebServerFactory(0);
        factory.setAddress(InetAddress.getByName("127.0.0.1"));
        factory.addEngineValves(new RemoteIpValve());
        new GpuQuotaWebhookPeer().customize(factory);
        assertThat(factory.getAdditionalConnectors()).isEmpty();
        var server = factory.getWebServer(ctx -> ctx.addServlet("probe", new HttpServlet() {
            @Override
            protected void doPost(HttpServletRequest req, HttpServletResponse res) throws IOException {
                String cluster = req.getRequestURI().substring("/admission/gpu/".length());
                var result = controller.validate(cluster, req);
                res.setStatus(result.getStatusCode().value());
                if (result.getBody() != null) res.getWriter().print(result.getBody().getResponse().getUid());
            }
        }).addMapping("/admission/gpu/*"));
        try (var client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            server.start();
            String base = "http://127.0.0.1:" + server.getPort() + "/admission/gpu/";
            var accepted = probe(client, base + "west");
            assertThat(accepted.statusCode()).isEqualTo(200);
            assertThat(accepted.body()).isEqualTo("probe-uid");
            assertThat(probe(client, base + "east").statusCode()).isEqualTo(403);
            assertThat(probe(client, base + "unknown").statusCode()).isEqualTo(403);
            verifyNoInteractions(admission);
        } finally {
            server.stop();
            server.destroy();
        }
    }

    private static HttpResponse<String> probe(HttpClient client, String url) throws Exception {
        String review = """
                {"apiVersion":"admission.k8s.io/v1","kind":"AdmissionReview","request":{
                "uid":"probe-uid","kind":{"kind":"Pod"},"operation":"CREATE","dryRun":true,
                "name":"gpu-quota-probe-62aface7-84d9-4912-adbd-068cbc913dbd"}}
                """;
        return client.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(5))
                .header("Content-Type", "application/json").header("X-Forwarded-For", "192.0.2.10")
                .POST(HttpRequest.BodyPublishers.ofString(review)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
