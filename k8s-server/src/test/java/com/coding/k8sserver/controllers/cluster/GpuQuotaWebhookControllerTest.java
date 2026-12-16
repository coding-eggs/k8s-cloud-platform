package com.coding.k8sserver.controllers.cluster;

import com.coding.k8sserver.configs.GpuQuotaWebhookPeer;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.coding.k8sserver.services.GpuQuotaAdmissionService;
import com.coding.k8sserver.services.GpuQuotaWebhookSources;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionResponseBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GpuQuotaWebhookControllerTest {
    private final GpuQuotaWebhookProperties settings = new GpuQuotaWebhookProperties();
    private final GpuQuotaAdmissionService admission = mock(GpuQuotaAdmissionService.class);
    private final GpuQuotaWebhookController controller = new GpuQuotaWebhookController(new GpuQuotaWebhookSources(settings, null), admission);

    private MockHttpServletRequest request(String name, boolean dryRun) throws Exception {
        settings.setSourceIps(Map.of("west", "192.0.2.10, 192.0.2.11", "east", "192.0.2.12"));
        var http = new MockHttpServletRequest();
        settings.setBaseUrl("https://gpu.example.org");
        http.setAttribute(GpuQuotaWebhookPeer.PEER_ADDRESS, "192.0.2.10");
        http.setContent(("""
                {"apiVersion":"admission.k8s.io/v1","kind":"AdmissionReview","request":{
                  "uid":"review-uid","kind":{"group":"","version":"v1","kind":"Pod"},
                  "resource":{"group":"","version":"v1","resource":"pods"},"operation":"CREATE",
                  "name":"%s","dryRun":%s,"namespace":"training","object":{"apiVersion":"v1","kind":"Pod"}}}
                """.formatted(name, dryRun)).getBytes(StandardCharsets.UTF_8));
        return http;
    }

    @Test void rejectsWrongClusterAndForwardedHeadersWithoutEnteringLedger() throws Exception {
        var wrong = request("worker", false);
        assertThat(controller.validate("east", wrong).getStatusCode().value()).isEqualTo(403);
        var spoofed = request("worker", false);
        spoofed.setAttribute(GpuQuotaWebhookPeer.PEER_ADDRESS, "192.0.2.99");
        spoofed.addHeader("X-Forwarded-For", "192.0.2.10");
        spoofed.addHeader("X-Forwarded-Proto", "https");
        assertThat(controller.validate("west", spoofed).getStatusCode().value()).isEqualTo(403);
        var missingPeer = request("worker", false);
        missingPeer.removeAttribute(GpuQuotaWebhookPeer.PEER_ADDRESS);
        missingPeer.setRemoteAddr("192.0.2.10");
        assertThat(controller.validate("west", missingPeer).getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(admission);
    }

    @Test void acceptsHttpFromBothTrustedAddressesAfterTlsTermination() throws Exception {
        var http = request("ordinary", false);
        when(admission.admit(eq("west"), any())).thenReturn(new AdmissionResponseBuilder().withAllowed(true).build());
        assertThat(controller.validate("west", http).getBody().getResponse().getAllowed()).isTrue();
        http = request("ordinary", false);
        http.setAttribute(GpuQuotaWebhookPeer.PEER_ADDRESS, "192.0.2.11");
        assertThat(controller.validate("west", http).getBody().getResponse().getAllowed()).isTrue();
    }

    @Test void passesDryRunToAdmissionAndEchoesReviewUid() throws Exception {
        when(admission.admit(eq("west"), any())).thenReturn(new AdmissionResponseBuilder().withAllowed(true).build());
        var result = controller.validate("west", request("ordinary", true)).getBody();
        assertThat(result.getResponse().getUid()).isEqualTo("review-uid");
        assertThat(result.getResponse().getAllowed()).isTrue();
        assertThat(result.getRequest()).isNull();
        verify(admission).admit(eq("west"), argThat(req -> Boolean.TRUE.equals(req.getDryRun())));
    }

    @Test void dryRunProbeAnswersWithChallengeButAnActualCreateStillUsesAdmission() throws Exception {
        String name = "gpu-quota-probe-62aface7-84d9-4912-adbd-068cbc913dbd";
        var proof = controller.validate("west", request(name, true)).getBody().getResponse();
        assertThat(proof.getAllowed()).isFalse();
        assertThat(proof.getStatus().getCode()).isEqualTo(403);
        assertThat(proof.getStatus().getMessage()).isEqualTo("gpu quota admission probe " + name);
        verifyNoInteractions(admission);
        when(admission.admit(eq("west"), any())).thenThrow(new IllegalStateException("backend offline"));
        var offline = controller.validate("west", request(name, false)).getBody().getResponse();
        assertThat(offline.getAllowed()).isFalse();
        assertThat(offline.getStatus().getCode()).isEqualTo(503);
        assertThat(offline.getStatus().getMessage()).doesNotContain(name);
    }
}
