package com.coding.k8sserver.components;

import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.IngressListenerDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetRequestDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证监听器资源的父级引用与状态条件。 */
class IngressListenerSetObjectsTest {

    private static IngressListenerDTO listener(String name, int port, String protocol) {
        IngressListenerDTO l = new IngressListenerDTO();
        l.setName(name);
        l.setPort(port);
        l.setProtocol(protocol);
        return l;
    }

    private static IngressListenerSetRequestDTO req(String ns, List<IngressListenerDTO> listeners) {
        IngressListenerSetRequestDTO r = new IngressListenerSetRequestDTO();
        r.setClusterId("c1");
        r.setNamespace(ns);
        r.setName("platform-ingress");
        r.setParentNamespace("istio-system");
        r.setParentName("external-gateway");
        r.setNamespaceLabels(Map.of("ingress.platform.coding/ports", "true"));
        r.setListeners(listeners);
        return r;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(GenericKubernetesResource r) {
        return (Map<String, Object>) r.getAdditionalProperties().get("spec");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listeners(GenericKubernetesResource r) {
        return (List<Map<String, Object>>) spec(r).get("listeners");
    }

    @Test
    void buildsListenerSetWithSameNamespaceRoutes() {
        GenericKubernetesResource r = IngressListenerSetObjects.build(req("shop", List.of(
                listener("p20001", 20001, "HTTP"), listener("p20002", 20002, "TCP"))));
        assertThat(r.getApiVersion()).isEqualTo("gateway.networking.k8s.io/v1");
        assertThat(r.getKind()).isEqualTo("ListenerSet");
        assertThat(r.getMetadata().getNamespace()).isEqualTo("shop");
        assertThat(r.getMetadata().getName()).isEqualTo("platform-ingress");
        assertThat(r.getMetadata().getLabels()).containsEntry("platform.coding/managed", "true");
        assertThat(spec(r).get("parentRef")).isEqualTo(Map.of("group", "gateway.networking.k8s.io",
                "kind", "Gateway", "name", "external-gateway", "namespace", "istio-system"));
        assertThat(listeners(r)).extracting(l -> l.get("allowedRoutes"))
                .containsOnly(Map.of("namespaces", Map.of("from", "Same")));
        assertThat(listeners(r)).extracting(l -> l.get("protocol")).containsExactly("HTTP", "TCP");
        assertThat(listeners(r)).extracting(l -> l.get("port")).containsExactly(20001, 20002);
    }

    private static IngressListenerDTO https() {
        return listener("p20003-https", 20003, "https");
    }

    @Test
    void terminatesHttpsWithFixedPlatformSecretAndRestrictsRoutes() {
        IngressListenerSetRequestDTO request = req("shop", List.of(listener("p20001", 20001, "HTTP"),
                listener("p20002", 20002, "TCP"), https()));
        IngressListenerSetObjects.validate(request);
        GenericKubernetesResource resource = IngressListenerSetObjects.build(request);
        List<Map<String, Object>> entries = listeners(resource);
        assertThat(entries.get(0)).doesNotContainKeys("hostname", "tls");
        assertThat(entries.get(1)).doesNotContainKeys("hostname", "tls");
        assertThat(entries.get(2)).containsEntry("hostname", "ackcp.cloud")
                .containsEntry("protocol", "HTTPS")
                .containsEntry("allowedRoutes", Map.of("namespaces", Map.of("from", "Same")))
                .containsEntry("tls", Map.of("mode", "Terminate", "certificateRefs",
                        List.of(Map.of("kind", "Secret", "name", "ackcp-cloud-tls",
                                "namespace", "istio-system", "group", ""))));
        IngressListenerSetStatusDTO.Listener status = IngressListenerSetObjects.status(resource).getListeners().get(2);
        assertThat(status.getTlsSecret()).isEqualTo("ackcp-cloud-tls");
        assertThat(status.getHostname()).isEqualTo("ackcp.cloud");
        assertThat(status.isProgrammed()).isFalse();
    }

    @Test
    void restrictsHttpsToPlatformGatewayAndDedicatedSection() {
        IngressListenerSetRequestDTO otherSet = req("shop", List.of(https()));
        otherSet.setName("custom-set");
        IngressListenerSetRequestDTO otherNamespace = req("shop", List.of(https()));
        otherNamespace.setParentNamespace("shop");
        IngressListenerSetRequestDTO otherGateway = req("shop", List.of(https()));
        otherGateway.setParentName("custom-gateway");
        for (IngressListenerSetRequestDTO request : List.of(otherSet, otherNamespace, otherGateway)) {
            assertThatThrownBy(() -> IngressListenerSetObjects.validate(request))
                    .hasMessageContaining("istio-system/external-gateway");
            assertThatThrownBy(() -> IngressListenerSetObjects.build(request))
                    .hasMessageContaining("istio-system/external-gateway");
        }
        IngressListenerDTO oldSection = https();
        oldSection.setName("p20003");
        assertThatThrownBy(() -> IngressListenerSetObjects.validate(req("shop", List.of(oldSection))))
                .hasMessageContaining("sectionName");
        assertThatThrownBy(() -> IngressListenerSetObjects.validate(req("shop",
                List.of(listener("p1", 1, "TLS"))))).hasMessageContaining("只支持");
    }

    @Test
    void resolvedLocalOrMismatchedCertificateDoesNotCountAsPlatformHttps() {
        GenericKubernetesResource resource = IngressListenerSetObjects.build(req("shop", List.of(https())));
        resource.setAdditionalProperty("status", Map.of("listeners", List.of(Map.of("name", "p20003-https",
                "conditions", List.of(Map.of("type", "Programmed", "status", "True"),
                        Map.of("type", "ResolvedRefs", "status", "True"))))));
        Map<String, Object> entry = listeners(resource).getFirst();
        Object validTls = entry.get("tls");
        Map<String, String> ref =
                Map.of("name", "ackcp-cloud-tls", "namespace", "istio-system", "group", "", "kind", "Secret");
        for (Map<String, String> bad : List.of(
                Map.of("name", "ackcp-cloud-tls", "group", "", "kind", "Secret"),
                Map.of("name", "ackcp-cloud-tls", "namespace", "shop", "group", "", "kind", "Secret"),
                Map.of("name", "custom-tls", "namespace", "istio-system", "group", "", "kind", "Secret"),
                Map.of("name", "ackcp-cloud-tls", "namespace", "istio-system", "group", "other", "kind", "Secret"),
                Map.of("name", "ackcp-cloud-tls", "namespace", "istio-system", "group", "", "kind", "ConfigMap"))) {
            entry.put("tls", Map.of("mode", "Terminate", "certificateRefs", List.of(bad)));
            assertUnexpectedHttps(resource);
        }
        entry.put("tls", Map.of("mode", "Terminate", "certificateRefs", List.of(ref, ref)));
        assertUnexpectedHttps(resource);
        entry.put("tls", Map.of("mode", "Passthrough", "certificateRefs", List.of(ref)));
        assertUnexpectedHttps(resource);
        entry.put("tls", validTls);
        entry.put("hostname", "shop.example.com");
        assertUnexpectedHttps(resource);
        entry.put("hostname", "ackcp.cloud");
        spec(resource).put("parentRef", Map.of("group", "gateway.networking.k8s.io", "kind", "Gateway",
                "namespace", "shop", "name", "external-gateway"));
        assertUnexpectedHttps(resource);
    }

    private static void assertUnexpectedHttps(GenericKubernetesResource resource) {
        IngressListenerSetStatusDTO.Listener status =
                IngressListenerSetObjects.status(resource).getListeners().getFirst();
        assertThat(status.getTlsSecret()).isNull();
        assertThat(status.isProgrammed()).isFalse();
        assertThat(status.getReason()).isEqualTo("InvalidCertificateRef");
    }

    private static IngressListenerSetStatusDTO.Listener httpsStatus(List<?> conditions) {
        GenericKubernetesResource resource = IngressListenerSetObjects.build(req("shop", List.of(https())));
        resource.getMetadata().setGeneration(2L);
        resource.setAdditionalProperty("status", Map.of("listeners", List.of(
                Map.of("name", "p20003-https", "conditions", conditions))));
        return IngressListenerSetObjects.status(resource).getListeners().getFirst();
    }

    @Test
    void statusRejectsStaleOrUnresolvedReferencesEvenWhenProgrammed() {
        Map<String, ?> programmed = Map.of("type", "Programmed", "status", "True", "observedGeneration", 2L);
        Map<String, ?> resolved = Map.of("type", "ResolvedRefs", "status", "True", "observedGeneration", 2);
        Map<String, String> invalid = Map.of("type", "ResolvedRefs", "status", "False",
                "reason", "InvalidCertificateRef", "message", "missing ackcp-cloud-tls");
        for (List<? extends Map<String, ?>> conditions : List.of(List.of(programmed, invalid), List.of(invalid, programmed))) {
            IngressListenerSetStatusDTO.Listener status = httpsStatus(conditions);
            assertThat(status.isProgrammed()).isFalse();
            assertThat(status.getReason()).isEqualTo("InvalidCertificateRef");
            assertThat(status.getMessage()).isEqualTo("missing ackcp-cloud-tls");
        }
        assertThat(httpsStatus(List.of(programmed)).isProgrammed()).isFalse();
        assertThat(httpsStatus(List.of(programmed, resolved)).isProgrammed()).isTrue();
        assertThat(httpsStatus(List.of(programmed, resolved, Map.of("type", "Accepted", "status", "False")))
                .isProgrammed()).isFalse();
        assertThat(httpsStatus(List.of(resolved, Map.of("type", "Programmed", "status", "True",
                "observedGeneration", 1))).isProgrammed()).isFalse();
        IngressListenerSetStatusDTO.Listener conflict = httpsStatus(List.of(programmed, invalid, Map.of(
                "type", "Conflicted", "status", "True", "reason", "PortUnavailable")));
        assertThat(conflict.isProgrammed()).isFalse();
        assertThat(conflict.isConflicted()).isTrue();
        assertThat(conflict.getReason()).isEqualTo("PortUnavailable");
    }

    @Test
    void parentAddressWarningDoesNotHideProgrammedListeners() {
        GenericKubernetesResource resource = IngressListenerSetObjects.build(req("shop", List.of(https())));
        resource.setAdditionalProperty("status", Map.of("conditions", List.of(
                Map.of("type", "Programmed", "status", "False", "reason", "AddressNotUsable")),
                "listeners", List.of(Map.of("name", "p20003-https", "conditions", List.of(
                        Map.of("type", "Programmed", "status", "True"),
                        Map.of("type", "ResolvedRefs", "status", "True"))))));
        assertThat(IngressListenerSetObjects.status(resource).getListeners().getFirst().isProgrammed()).isTrue();
        resource.setAdditionalProperty("status", Map.of("conditions", List.of(
                Map.of("type", "Programmed", "status", "False", "reason", "Invalid")),
                "listeners", List.of(Map.of("name", "p20003-https", "conditions", List.of(
                        Map.of("type", "Programmed", "status", "True"),
                        Map.of("type", "ResolvedRefs", "status", "True"))))));
        assertThat(IngressListenerSetObjects.status(resource).getListeners().getFirst().isProgrammed()).isFalse();
    }

    @Test
    void listenerSetRejectionIsVisibleEvenWithoutChildConditions() {
        GenericKubernetesResource resource = IngressListenerSetObjects.build(req("shop", List.of(https())));
        resource.setAdditionalProperty("status", Map.of("conditions", List.of(Map.of(
                "type", "Accepted", "status", "False", "reason", "NotAllowed", "message", "parent rejected"))));
        IngressListenerSetStatusDTO.Listener status =
                IngressListenerSetObjects.status(resource).getListeners().getFirst();
        assertThat(status.isProgrammed()).isFalse();
        assertThat(status.getReason()).isEqualTo("NotAllowed");
        assertThat(status.getMessage()).isEqualTo("parent rejected");
    }

    @Test
    void rejectsBadListeners() {
        assertThatThrownBy(() -> IngressListenerSetObjects.validate(req("shop",
                List.of(listener("a", 20001, "HTTP"), listener("a", 20002, "HTTP"))))).hasMessageContaining("重复");
        assertThatThrownBy(() -> IngressListenerSetObjects.validate(req("shop",
                List.of(listener("a", 20001, "HTTP"), listener("b", 20001, "TCP"))))).hasMessageContaining("重复");
        assertThatThrownBy(() -> IngressListenerSetObjects.validate(req("shop",
                List.of(listener("a", 70000, "HTTP"))))).hasMessageContaining("端口");
        List<IngressListenerDTO> many = new ArrayList<>();
        for (int i = 0; i < 65; i++) {
            many.add(listener("p" + i, 20000 + i, "HTTP"));
        }
        assertThatThrownBy(() -> IngressListenerSetObjects.validate(req("shop", many))).hasMessageContaining("64");
        IngressListenerSetObjects.validate(req("shop", List.of()));   // 空 = 删除，合法
    }

    @Test
    void onlyTrustsTheHostnameAndSecretConfiguredOnTheParentGateway() {
        AppGatewayHttps.Settings custom = new AppGatewayHttps.Settings("api.demo.test", "demo-tls");
        GenericKubernetesResource resource = IngressListenerSetObjects.build(req("shop", List.of(https())), custom);
        IngressListenerSetStatusDTO.Listener result =
                IngressListenerSetObjects.status(resource, custom).getListeners().getFirst();
        assertThat(result.getHostname()).isEqualTo("api.demo.test");
        assertThat(result.getTlsSecret()).isEqualTo("demo-tls");
        for (AppGatewayHttps.Settings mismatch : List.of(new AppGatewayHttps.Settings("foo.demo.test", "demo-tls"),
                new AppGatewayHttps.Settings("api.demo.test", "old-tls"))) {
            assertThat(IngressListenerSetObjects.status(resource, mismatch).getListeners().getFirst().getTlsSecret())
                    .isNull();
        }
    }
}
