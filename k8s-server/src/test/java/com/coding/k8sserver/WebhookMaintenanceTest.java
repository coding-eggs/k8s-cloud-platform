package com.coding.k8sserver;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO.Action;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO.Request;
import com.coding.k8score.operations.core.AdmissionWebhookOperations;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;

class WebhookMaintenanceTest {
    private static final String PREFIX = "/apis/admissionregistration.k8s.io/v1/";
    private static final String VALID = PREFIX + "validatingwebhookconfigurations/demo";
    private static final String MUTATE = PREFIX + "mutatingwebhookconfigurations/demo";
    private static final String SERVICE = "/api/v1/namespaces/ops/services/demo";
    private static final String NAME = "one.example.org";
    private KubernetesApiFixture api;
    private AdmissionWebhookOperations operations;

    @BeforeEach void setup() throws Exception {
        api = new KubernetesApiFixture();
        operations = new AdmissionWebhookOperations(api.client);
    }

    @AfterEach void close() { api.close(); }

    private static Map<String, Object> config(String type, boolean paused, boolean sibling) {
        var conditions = List.of(Map.of("name", "existing", "expression", "sensitive"),
                Map.of("name", "platform.coding.com/paused", "expression", "false"));
        var hook = Map.of("name", NAME, "timeoutSeconds", 10, "failurePolicy", "Fail",
                "clientConfig", Map.of("caBundle", "c2Vuc2l0aXZl", "service", Map.of(
                        "namespace", "ops", "name", "demo", "path", "/sensitive")),
                "matchConditions", paused ? conditions : conditions.subList(0, 1),
                "rules", List.of(Map.of("resources", List.of("pods"), "scope", "Namespaced")));
        var other = Map.of("name", "two.example.org", "clientConfig", Map.of("url", "https://example.org/other"));
        return Map.of("kind", type + "WebhookConfiguration", "apiVersion", "admissionregistration.k8s.io/v1",
                "metadata", Map.of("name", "demo", "uid", "u1", "resourceVersion", "18"),
                "webhooks", sibling ? List.of(other, hook) : List.of(hook));
    }

    private static Request request(String type, Action action) {
        return new Request("c1", type, "demo", NAME, "u1", "18", action, "Ignore", 3, NAME);
    }

    @Test void previewIsScopedAndRedacted() {
        api.get(VALID, config("Validating", false, true));
        api.get("/api/v1/namespaces", Map.of("kind", "NamespaceList", "apiVersion", "v1",
                "items", List.of(Map.of("metadata", Map.of("name", "foo")))));
        var preview = operations.preview(request("Validating", null));
        assertThat(preview.namespaces()).containsExactly("foo");
        assertThat(preview.clusterScope()).isFalse();
        assertThat(preview.hookCount()).isEqualTo(2);
        assertThat(preview.yaml()).contains(NAME, "existing").doesNotContain("sensitive", "c2Vuc2l0aXZl", "two.example.org");
    }

    @Test void pauseAndResumeOnlyTouchPlatformCondition() {
        api.get(VALID, config("Validating", false, true));
        api.write("PATCH", VALID, 200, config("Validating", true, true));
        assertThat(operations.change(request("Validating", Action.PAUSE))).contains("active Fail/10s -> paused Fail/10s");
        assertThat(api.written("PATCH", VALID)).contains("/metadata/uid", "/metadata/resourceVersion",
                "/webhooks/1/matchConditions/-", "platform.coding.com/paused").doesNotContain("sensitive", "/webhooks/0");
        api.get(VALID, config("Validating", true, true));
        api.write("PATCH", VALID, 200, config("Validating", false, true));
        assertThat(operations.change(request("Validating", Action.RESUME))).contains("paused Fail/10s -> active Fail/10s");
        assertThat(api.written("PATCH", VALID)).contains("/webhooks/1/matchConditions/1").doesNotContain("sensitive");
    }

    @Test void mutatingPolicyChangesAreBoundedAndAuditable() {
        api.get(MUTATE, config("Mutating", false, false));
        for (int timeout : List.of(0, 31)) {
            var invalid = new Request("c1", "Mutating", "demo", NAME, "u1", "18", Action.UPDATE, "Fail", timeout, NAME);
            assertThatThrownBy(() -> operations.change(invalid)).isInstanceOf(CloudPlatformException.class);
        }
        assertThat(api.written("PATCH", MUTATE)).isNull();
        api.write("PATCH", MUTATE, 200, Map.of("kind", "MutatingWebhookConfiguration",
                "apiVersion", "admissionregistration.k8s.io/v1", "metadata", Map.of("name", "demo"),
                "webhooks", List.of(Map.of("name", NAME, "failurePolicy", "Ignore", "timeoutSeconds", 3))));
        assertThat(operations.change(request("Mutating", Action.UPDATE))).contains("Fail/10s -> active Ignore/3s");
        assertThat(api.written("PATCH", MUTATE)).contains("/webhooks/0/failurePolicy", "/webhooks/0/timeoutSeconds");
    }

    @Test void staleVersionRecreatedUidMissingConfirmationAndManagedConfigAreRejected() {
        api.get(VALID, config("Validating", false, false));
        for (var bad : List.of(
                new Request("c1", "Validating", "demo", NAME, "u1", "17", Action.PAUSE, null, null, NAME),
                new Request("c1", "Validating", "demo", NAME, "u2", "18", Action.PAUSE, null, null, NAME),
                new Request("c1", "Validating", "demo", NAME, "u1", "18", Action.PAUSE, null, null, "wrong"))) {
            assertThatThrownBy(() -> operations.change(bad)).isInstanceOf(CloudPlatformException.class);
        }
        var managed = new java.util.HashMap<>(config("Validating", false, false));
        managed.put("metadata", Map.of("name", "demo", "uid", "u1", "resourceVersion", "18",
                "labels", Map.of("app.kubernetes.io/managed-by", "platform-gpu-quota")));
        api.get(VALID, managed);
        assertThatThrownBy(() -> operations.change(request("Validating", Action.PAUSE))).isInstanceOf(CloudPlatformException.class);
        assertThat(api.written("PATCH", VALID)).isNull();
    }

    @Test void cleanupRechecksServiceAndOnlyDeletesTheLastEntry() {
        api.get(VALID, config("Validating", false, false));
        api.write("DELETE", VALID, 200, config("Validating", false, false));
        assertThat(operations.change(request("Validating", Action.CLEANUP))).contains("delete configuration");
        assertThat(api.written("DELETE", VALID)).contains("preconditions", "resourceVersion", "18");
        api.get(MUTATE, config("Mutating", false, true));
        api.write("PATCH", MUTATE, 200, Map.of("kind", "MutatingWebhookConfiguration",
                "apiVersion", "admissionregistration.k8s.io/v1", "metadata", Map.of("name", "demo"),
                "webhooks", List.of(Map.of("name", "two.example.org"))));
        assertThat(operations.change(request("Mutating", Action.CLEANUP))).contains("remove hook");
        assertThat(api.written("PATCH", MUTATE)).contains("/webhooks/1", "remove").doesNotContain("/webhooks/0");
        assertThat(api.written("DELETE", MUTATE)).isNull();
    }

    @Test void concurrentChangeAndDroppedPauseMarkerDoNotReportSuccess() {
        api.get(VALID, config("Validating", false, false));
        api.write("PATCH", VALID, 409, Map.of("kind", "Status", "apiVersion", "v1", "code", 409,
                "reason", "Conflict", "message", "sensitive"));
        assertThatThrownBy(() -> operations.change(request("Validating", Action.PAUSE)))
                .isInstanceOf(CloudPlatformException.class).hasMessageNotContaining("sensitive");
        api.write("PATCH", VALID, 200, config("Validating", false, false));
        assertThatThrownBy(() -> operations.change(request("Validating", Action.PAUSE)))
                .isInstanceOf(CloudPlatformException.class);
    }

    @Test void forbiddenOrExistingServiceDoesNotPermitCleanup() {
        api.get(VALID, config("Validating", false, false));
        api.forbid(SERVICE);
        assertThatThrownBy(() -> operations.change(request("Validating", Action.CLEANUP))).isInstanceOf(CloudPlatformException.class);
        api.get(SERVICE, Map.of("kind", "Service", "apiVersion", "v1", "metadata", Map.of("name", "demo")));
        assertThatThrownBy(() -> operations.change(request("Validating", Action.CLEANUP))).isInstanceOf(CloudPlatformException.class);
        assertThat(api.written("DELETE", VALID)).isNull();
    }
}
