package com.coding.k8sserver.controllers.cluster;

import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import com.coding.k8sserver.services.GpuQuotaAdmissionService;
import com.coding.k8sserver.services.GpuQuotaWebhookRegistration;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionRequest;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionResponse;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionResponseBuilder;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionReview;
import io.fabric8.kubernetes.api.model.admission.v1.AdmissionReviewBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.security.cert.X509Certificate;

@RestController
@RequiredArgsConstructor
@Slf4j
public class GpuQuotaWebhookController implements AccessBoundaryAware {
    // Fallback for any route other than the explicitly permitted mTLS callback.
    @Override public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }
    private static final KubernetesSerialization JSON = new KubernetesSerialization();
    private final GpuQuotaWebhookProperties tls;
    private final GpuQuotaAdmissionService admission;

    @PostMapping(value = "/admission/gpu/{cluster}", consumes = "application/json", produces = "application/json")
    public ResponseEntity<AdmissionReview> validate(@PathVariable String cluster, HttpServletRequest http) throws IOException {
        // Only the TLS connector's peer certificate is trusted. Proxy-provided certificate headers
        // and AdmissionReview.userInfo are never used to authenticate the callback.
        var peer = http.getAttribute("jakarta.servlet.request.X509Certificate");
        if (!http.isSecure() || !(peer instanceof X509Certificate[] chain) || chain.length == 0
                || !tls.authenticates(cluster, chain[0])) return ResponseEntity.status(403).build();

        AdmissionReview review;
        try {
            review = JSON.unmarshal(http.getInputStream(), AdmissionReview.class);
        } catch (RuntimeException e) {
            return ResponseEntity.badRequest().build();
        }
        if (review == null || !"admission.k8s.io/v1".equals(review.getApiVersion())
                || !"AdmissionReview".equals(review.getKind()) || review.getRequest() == null
                || review.getRequest().getUid() == null || review.getRequest().getUid().isBlank()) {
            return ResponseEntity.badRequest().build();
        }
        AdmissionRequest req = review.getRequest();
        AdmissionResponse decision;
        if (Boolean.TRUE.equals(req.getDryRun()) && "CREATE".equals(req.getOperation())
                && req.getKind() != null && "Pod".equals(req.getKind().getKind()) && req.getName() != null
                && req.getName().matches(GpuQuotaWebhookRegistration.PROBE_PREFIX + "[0-9a-f-]{36}")) {
            decision = deny(403, GpuQuotaWebhookRegistration.PROBE_MESSAGE + req.getName());
        } else {
            try {
                decision = admission.admit(cluster, req);
                if (decision == null || decision.getAllowed() == null) throw new IllegalStateException();
            } catch (RuntimeException e) {
                log.error("GPU quota admission unavailable for cluster {} admission UID {}", cluster, req.getUid(), e);
                decision = deny(503, "GPU 准入暂不可用，请稍后重试");
            }
        }
        decision.setUid(req.getUid());
        return ResponseEntity.ok(new AdmissionReviewBuilder().withApiVersion("admission.k8s.io/v1")
                .withKind("AdmissionReview").withResponse(decision).build());
    }

    private static AdmissionResponse deny(int code, String message) {
        return new AdmissionResponseBuilder().withAllowed(false)
                .withStatus(new StatusBuilder().withCode(code).withMessage(message).build()).build();
    }
}
