package com.coding.k8sserver.controllers.cluster;

import com.coding.k8sserver.configs.GpuQuotaHttpsConfiguration;
import com.coding.k8sserver.services.GpuQuotaWebhookSources;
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

@RestController
@RequiredArgsConstructor
@Slf4j
public class GpuQuotaWebhookController implements AccessBoundaryAware {
    // Fallback for any route other than the dedicated HTTPS callback.
    @Override public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }
    private static final KubernetesSerialization JSON = new KubernetesSerialization();
    private final GpuQuotaWebhookSources sources;
    private final GpuQuotaAdmissionService admission;

    @PostMapping(value = "/admission/gpu/{cluster}", consumes = "application/json", produces = "application/json")
    public ResponseEntity<AdmissionReview> validate(@PathVariable String cluster, HttpServletRequest http) throws IOException {
        Object peer = http.getAttribute(GpuQuotaHttpsConfiguration.PEER_ADDRESS);
        if (!http.isSecure() || !(peer instanceof String address)) return ResponseEntity.status(403).build();
        try {
            if (!sources.allows(cluster, address)) {
                log.warn("GPU admission rejected source {} for cluster {}", address, cluster);
                return ResponseEntity.status(403).build();
            }
        } catch (RuntimeException e) {
            log.warn("GPU admission source verification failed for cluster {}", cluster, e);
            return ResponseEntity.status(403).build();
        }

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
