package com.coding.k8sserver;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO.*;
import com.coding.k8score.operations.core.NativeAdmissionOperations;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static com.coding.common.models.k8s.dto.NativeAdmissionDTO.Kind.*;
import static org.assertj.core.api.Assertions.*;

/** 验证不支持原生准入与查询成功但无配置的区别。 */
class NativeAdmissionTest {
    private static final String VERSION = "admissionregistration.k8s.io/v1";
    private static final String P = "/apis/" + VERSION + "/validatingadmissionpolicies";
    private static final String B = "/apis/" + VERSION + "/validatingadmissionpolicybindings";
    private static final Map<String, Object> POLICY = Map.of("validations", List.of(Map.of("expression", "true")));
    private static final Map<String, Object> BINDING = Map.of("policyName", "demo", "validationActions", List.of("Deny"));
    private KubernetesApiFixture api;
    private NativeAdmissionOperations ops;

    @BeforeEach void setup() throws Exception {
        api = new KubernetesApiFixture();
        ops = new NativeAdmissionOperations(api.client);
    }

    @AfterEach void close() { api.close(); }

    private Map<String, Object> item(Kind kind, String version, boolean managed) {
        return Map.of("apiVersion", VERSION, "kind", kind.name(),
                "metadata", Map.of("name", "demo", "uid", "a", "generation", 4, "resourceVersion", version,
                        "annotations", managed ? Map.of("meta.helm.sh/release-name", "app") : Map.of("keep", "original")),
                "spec", kind == ValidatingAdmissionPolicy ? POLICY : BINDING,
                "status", Map.of("typeChecking", Map.of("expressionWarnings",
                        List.of(Map.of("fieldRef", "spec.validations[0]", "warning", "unknown field")))));
    }

    private void bindings(boolean linked) {
        api.get(B, Map.of("kind", "ValidatingAdmissionPolicyBindingList", "apiVersion", VERSION,
                "items", linked ? List.of(item(ValidatingAdmissionPolicyBinding, "4", false)) : List.of()));
    }

    private Request request(Kind kind, Action action, String confirmation, String previewId) {
        return new Request("cluster", kind, action, "demo", action == Action.CREATE ? null : "a",
                action == Action.CREATE ? null : "2", kind == ValidatingAdmissionPolicy ? POLICY : BINDING, confirmation, previewId);
    }

    @Test void unsupportedIsDifferentFromForbidden() {
        assertThat(ops.list().supported()).isFalse();
        api.forbid(P);
        assertThatThrownBy(ops::list).isInstanceOf(CloudPlatformException.class).hasMessageContaining("RBAC");
    }

    @Test void inventoryIncludesTypeWarningsAndOwnership() {
        api.get(P, Map.of("kind", "ValidatingAdmissionPolicyList", "apiVersion", VERSION,
                "items", List.of(item(ValidatingAdmissionPolicy, "2", true))));
        bindings(true);
        NativeAdmissionDTO result = ops.list();
        assertThat(result.bindings().getFirst().spec()).isEqualTo(BINDING);
        NativeAdmissionDTO.Entry p = result.policies().getFirst();
        assertThat(p.managedBy()).isEqualTo("Helm");
        assertThat(p.warnings()).containsExactly("spec.validations[0] unknown field");
        assertThat(p.pending()).isTrue();
    }

    @Test void createDetectsOrphanBindingsAndRequiresMatchingPreview() {
        bindings(true);
        Map<String, Object> response = item(ValidatingAdmissionPolicy, "2", false);
        api.write("DRY POST", P, 201, response);
        api.post(P, response);
        NativeAdmissionDTO.Preview preview = ops.preview(request(ValidatingAdmissionPolicy, Action.CREATE, null, null));
        assertThat(preview.deny()).isTrue();
        assertThat(preview.yaml()).contains("validations").doesNotContain("original", "unknown field");
        assertThat(api.written("DRY POST", P)).contains("validations");
        assertThatThrownBy(() -> ops.change(request(ValidatingAdmissionPolicy, Action.CREATE, "other", preview.previewId())))
                .hasMessageContaining("名称");
        assertThatThrownBy(() -> ops.change(request(ValidatingAdmissionPolicy, Action.CREATE, "demo", null)))
                .hasMessageContaining("重新预检");
        assertThat(api.posted(P)).isNull();
        ops.change(request(ValidatingAdmissionPolicy, Action.CREATE, "demo", preview.previewId()));
        assertThat(api.posted(P)).contains("validations").doesNotContain("original");
    }

    @Test void updatePreservesMetadataAndDetectsChangedBindings() {
        bindings(false);
        Map<String, Object> policy = item(ValidatingAdmissionPolicy, "2", false);
        api.get(P + "/demo", policy);
        api.write("DRY PUT", P + "/demo", 200, policy);
        api.write("PUT", P + "/demo", 200, policy);
        NativeAdmissionDTO.Preview preview = ops.preview(request(ValidatingAdmissionPolicy, Action.UPDATE, null, null));
        assertThat(api.written("PUT", P + "/demo")).isNull();
        bindings(true);
        NativeAdmissionDTO.Request write =
                request(ValidatingAdmissionPolicy, Action.UPDATE, "demo", preview.previewId());
        assertThatThrownBy(() -> ops.change(write)).hasMessageContaining("重新预检");
        bindings(false);
        ops.change(write);
        assertThat(api.written("PUT", P + "/demo")).contains("original", "\"resourceVersion\":\"2\"");
    }

    @Test void blockStaleManagedAndBoundPolicyDeletes() {
        NativeAdmissionDTO.Request request = request(ValidatingAdmissionPolicy, Action.DELETE, null, null);
        api.get(P + "/demo", item(ValidatingAdmissionPolicy, "3", false));
        assertThatThrownBy(() -> ops.preview(request)).hasMessageContaining("变化");
        api.get(P + "/demo", item(ValidatingAdmissionPolicy, "2", true));
        assertThatThrownBy(() -> ops.preview(request)).hasMessageContaining("仅可查看");
        api.get(P + "/demo", item(ValidatingAdmissionPolicy, "2", false));
        bindings(true);
        assertThatThrownBy(() -> ops.preview(request)).hasMessageContaining("解除");
        assertThat(api.written("DELETE", P + "/demo")).isNull();
    }

    @Test void bindingReferencesExistingPolicyAndChecksItsVersion() {
        NativeAdmissionDTO.Request request = request(ValidatingAdmissionPolicyBinding, Action.CREATE, null, null);
        assertThatThrownBy(() -> ops.preview(request)).hasMessageContaining("不存在");
        api.get(P + "/demo", item(ValidatingAdmissionPolicy, "2", false));
        api.write("DRY POST", B, 201, item(ValidatingAdmissionPolicyBinding, "1", false));
        NativeAdmissionDTO.Preview preview = ops.preview(request);
        api.get(P + "/demo", item(ValidatingAdmissionPolicy, "3", false));
        assertThatThrownBy(() -> ops.change(request(ValidatingAdmissionPolicyBinding, Action.CREATE, "demo", preview.previewId())))
                .hasMessageContaining("重新预检");
        assertThat(api.posted(B)).isNull();
    }

    @Test void orphanBindingCanBeDeletedWithVersionGuard() {
        Map<String, Object> binding = item(ValidatingAdmissionPolicyBinding, "2", false);
        api.get(B + "/demo", binding);
        api.write("DRY DELETE", B + "/demo", 200, binding);
        api.write("DELETE", B + "/demo", 200, binding);
        NativeAdmissionDTO.Preview preview =
                ops.preview(request(ValidatingAdmissionPolicyBinding, Action.DELETE, null, null));
        assertThat(api.written("DELETE", B + "/demo")).isNull();
        ops.change(request(ValidatingAdmissionPolicyBinding, Action.DELETE, "demo", preview.previewId()));
        assertThat(api.written("DELETE", B + "/demo")).contains("preconditions", "resourceVersion", "\"2\"");
    }

    @Test void changedPolicySpecRequiresAnotherPreviewEvenIfVersionsMatch() {
        bindings(false);
        api.write("DRY POST", P, 201, item(ValidatingAdmissionPolicy, "2", false));
        NativeAdmissionDTO.Preview preview = ops.preview(request(ValidatingAdmissionPolicy, Action.CREATE, null, null));
        NativeAdmissionDTO.Request altered = new Request("cluster", ValidatingAdmissionPolicy, Action.CREATE, "demo", null, null,
                Map.of("validations", List.of(Map.of("expression", "false"))), "demo", preview.previewId());
        assertThatThrownBy(() -> ops.change(altered)).hasMessageContaining("重新预检");
        assertThat(api.posted(P)).isNull();
    }

    @Test void renamedBindingTargetFromAdmissionCannotBypassDependencyReview() {
        api.get(P + "/demo", item(ValidatingAdmissionPolicy, "2", false));
        HashMap<String, Object> mutated = new HashMap<>(item(ValidatingAdmissionPolicyBinding, "1", false));
        mutated.put("spec", Map.of("policyName", "other", "validationActions", List.of("Warn")));
        api.write("DRY POST", B, 201, mutated);
        assertThatThrownBy(() -> ops.preview(request(ValidatingAdmissionPolicyBinding, Action.CREATE, null, null)))
                .hasMessageContaining("关联策略发生变化");
        assertThat(api.posted(B)).isNull();
    }

    @Test void apiValidationErrorIsSanitizedAndBlocksWrite() {
        bindings(false);
        api.write("DRY POST", P, 422, Map.of("kind", "Status", "apiVersion", "v1", "code", 422,
                "message", "private content", "details", Map.of("causes", List.of(Map.of("field", "spec.validations[0]")))));
        assertThatThrownBy(() -> ops.change(request(ValidatingAdmissionPolicy, Action.CREATE, "demo", "bad")))
                .hasMessageContaining("spec.validations[0]").hasMessageNotContaining("private content");
        assertThat(api.posted(P)).isNull();
    }
}
