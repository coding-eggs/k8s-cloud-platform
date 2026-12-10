package com.coding.k8sserver.controllers.cluster;

import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.coding.k8sserver.services.GpuQuotaAdmissionService;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionResponseBuilder;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.cert.X509Certificate;
import java.util.HexFormat;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class GpuQuotaWebhookControllerTest {
    private final GpuQuotaWebhookProperties tls = new GpuQuotaWebhookProperties();
    private final GpuQuotaAdmissionService admission = mock(GpuQuotaAdmissionService.class);
    private final GpuQuotaWebhookController controller = new GpuQuotaWebhookController(tls, admission);

    private MockHttpServletRequest request(String name, boolean dryRun) throws Exception {
        byte[] certBytes = "test-apiserver-certificate".getBytes(StandardCharsets.UTF_8);
        X509Certificate certificate = mock(X509Certificate.class);
        when(certificate.getEncoded()).thenReturn(certBytes);
        tls.setClientSha256(Map.of("west", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(certBytes)),
                "east", "c".repeat(64)));
        var http = new MockHttpServletRequest();
        http.setSecure(true);
        http.setAttribute("jakarta.servlet.request.X509Certificate", new X509Certificate[]{certificate});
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
        spoofed.removeAttribute("jakarta.servlet.request.X509Certificate");
        spoofed.addHeader("X-Forwarded-Client-Cert", "test-apiserver-certificate");
        assertThat(controller.validate("west", spoofed).getStatusCode().value()).isEqualTo(403);
        verifyNoInteractions(admission);
    }

    @Test void acceptsAnOverlappingRotationOnlyWithinTheSameCluster() throws Exception {
        var http = request("ordinary", false);
        String old = tls.getClientSha256().get("west");
        String next = "a".repeat(64);
        tls.setClientSha256(Map.of("west", next + "," + old));
        when(admission.admit(eq("west"), any())).thenReturn(new AdmissionResponseBuilder().withAllowed(true).build());
        assertThat(controller.validate("west", http).getBody().getResponse().getAllowed()).isTrue();
        tls.setClientSha256(Map.of("west", next + "," + old, "east", next));
        assertThat(controller.validate("west", http).getStatusCode().value()).isEqualTo(403);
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
