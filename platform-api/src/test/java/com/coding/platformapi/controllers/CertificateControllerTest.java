package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.AuditTargetResolver;
import com.coding.common.audit.Auditable;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.components.jwt.PlatformJwtAuthenticationConverter;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.services.CertificateService;
import com.coding.platformapi.services.ComponentFeatureGuard;
import com.coding.platformapi.services.NamespaceAccessGuard;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.reflect.MethodSignature;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证证书操作的接口契约。 */
class CertificateControllerTest {
    private static final Query QUERY = new Query("c", "demo");
    private static final UsageQuery USAGES = new UsageQuery("c", "demo", "web");
    private static final MountQuery MOUNT = new MountQuery("c", "demo", null);
    private static final Issue ISSUE = new Issue("c", "demo", "web", "web-tls", "Issuer", "internal",
            List.of("web.demo.svc"), List.of(), 90, 15, true, null);
    private static final Action ACTION = new Action("c", "demo", "web", "42");
    private static final IssuerSetup ISSUER = new IssuerSetup("c", "demo", "ClusterIssuer", "internal", "CA", "root",
            "c/cert-manager/uid/t/allocation");
    private static final Policy POLICY = new Policy("c", "demo", true, "Issuer", "internal",
            List.of("web.demo.svc"), List.of(), false, 90);

    private final JsonMapper json = JsonMapper.builder().build();
    private final K8sServerGateway gateway = mock(K8sServerGateway.class);
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final AuthContext auth = new AuthContext(json, "data");
    private final ComponentFeatureGuard guard = mock(ComponentFeatureGuard.class);
    private final CertificateService service = new CertificateService(new K8sComponentClient(gateway), auth,
            new NamespaceAccessGuard(allocations, auth), guard);
    private final ClusterCertificateController cluster = new ClusterCertificateController(service);
    private final TenantCertificateController tenant = new TenantCertificateController(service);

    private void login(List<String> roles, String tenantId, String... permissions) {
        HashMap<String, Object> data = new HashMap<String,Object>();
        data.put("username","alice");
        data.put("platformRoles",roles);
        if (!tenantId.isBlank()) {
            data.put("tenantInfo", Map.of("tenantId",tenantId));
        }
        Jwt jwt = Jwt.withTokenValue("test").header("alg","none").subject("alice").claim("data",data).build();
        JwtPermissionResolver resolver = Mockito.mock(JwtPermissionResolver.class);
        Mockito.when(resolver.view("alice",tenantId.isBlank() ? null : tenantId))
                .thenReturn(new AuthorizationView(roles,List.of(permissions)));
        PlatformJwtAuthenticationConverter converter = new PlatformJwtAuthenticationConverter("data", resolver);
        SecurityContextHolder.getContext().setAuthentication(converter.convert(jwt));
    }

    @AfterEach void clear() {
        SecurityContextHolder.clearContext();
    }

    @Test void missingCertManagerBlocksIssuanceButAllowsDisablingAndDeleting() {
        login(List.of("admin"), "", "platform:cluster:manage");
        doThrow(new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, "cert-manager 未安装"))
                .when(guard).require(eq("c"), eq("gateway-tls"), anyString());
        assertThatThrownBy(() -> cluster.issue(ISSUE)).hasMessageContaining("cert-manager");
        assertThatThrownBy(() -> cluster.update(ISSUE)).hasMessageContaining("cert-manager");
        assertThatThrownBy(() -> cluster.renew(ACTION)).hasMessageContaining("cert-manager");
        assertThatThrownBy(() -> cluster.issuer(ISSUER)).hasMessageContaining("cert-manager");
        assertThatThrownBy(() -> cluster.policy(POLICY)).hasMessageContaining("cert-manager");
        verifyNoInteractions(gateway);
        service.delete(true, ACTION);
        service.setPolicy(new Policy("c", "demo", false, "Issuer", "internal", List.of(), List.of(), false, 90));
    }

    @Test void adminRoleAndClusterPermissionAreBothRequired() {
        login(List.of("operator"), "", "platform:cluster:manage");
        assertThatThrownBy(() -> cluster.read(QUERY)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> cluster.issue(ISSUE)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> cluster.issuer(ISSUER)).isInstanceOf(CloudPlatformException.class);
        login(List.of("admin"), "");
        assertThatThrownBy(() -> cluster.issuer(ISSUER)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> cluster.policy(POLICY)).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(gateway);
    }

    @Test void tenantRequiresAnAssignedNamespaceAndCannotUsePlatformIdentity() {
        login(List.of("admin"), "t", "tenant:certificate:manage");
        assertThatThrownBy(() -> tenant.issue(ISSUE)).isInstanceOf(CloudPlatformException.class);
        login(List.of(), "", "tenant:certificate:read");
        assertThatThrownBy(() -> tenant.read(QUERY)).isInstanceOf(CloudPlatformException.class);
        verify(allocations).selectByTenantClusterNs("t", "c", "demo");
        login(List.of(), "t", "tenant:certificate:manage");
        assertThatThrownBy(() -> tenant.issue(ISSUE)).hasMessageContaining("无权访问该命名空间");
        verify(allocations, Mockito.times(2)).selectByTenantClusterNs("t", "c", "demo");
        verifyNoInteractions(gateway);
    }

    @Test void readPermissionCannotMutateCertificates() {
        login(List.of(), "t", "tenant:certificate:read");
        when(allocations.selectByTenantClusterNs("t", "c", "demo")).thenReturn(mock(PlatformTenantNamespace.class));
        assertThatThrownBy(() -> tenant.issue(ISSUE)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> tenant.update(ISSUE)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> tenant.renew(ACTION)).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> tenant.delete(ACTION)).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(gateway);
    }

    @Test void mountOptionsUseSecretListPermissionAndSignedTenantScope() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(cluster, tenant).build();
        login(List.of("admin"), "", "tenant:secret:list");
        mvc.perform(post("/certificates/mount-options").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(MOUNT))).andExpect(status().isOk());
        verify(gateway).exchange(eq(HttpMethod.POST), eq("/certificates/mount-options"), isNull(), eq(MOUNT), any());
        verifyNoInteractions(allocations);
        login(List.of(), "t", "tenant:secret:list");
        when(allocations.selectByTenantClusterNs("t", "c", "demo")).thenReturn(mock(PlatformTenantNamespace.class));
        tenant.mountOptions(MOUNT);
        verify(allocations).selectByTenantClusterNs("t", "c", "demo");
        verify(gateway).exchange(eq(HttpMethod.POST), eq("/certificates/mount-options"), isNull(),
                eq(new MountQuery("c", "demo", "t")), any());
        verify(gateway, times(2)).listResponseType(Mountable.class);
    }

    @Test void mountOptionsRejectMissingPermissionsForgedTenantsAndUnassignedNamespaces() {
        ManagedTlsCertificate.MountQuery forged = new MountQuery("c", "demo", "someone-else");
        login(List.of("admin"), "", "platform:cluster:manage");
        assertThatThrownBy(() -> tenant.mountOptions(MOUNT)).hasMessageContaining("Secret 列表权限");
        login(List.of(), "", "tenant:secret:list");
        assertThatThrownBy(() -> tenant.mountOptions(forged)).isInstanceOf(CloudPlatformException.class);
        login(List.of(), "t", "tenant:secret:list");
        assertThatThrownBy(() -> tenant.mountOptions(forged)).hasMessageContaining("租户ID不匹配");
        verifyNoInteractions(allocations);
        assertThatThrownBy(() -> tenant.mountOptions(MOUNT)).hasMessageContaining("无权访问该命名空间");
        assertThatThrownBy(() -> tenant.mountOptions(new MountQuery("c", " ", "t"))).hasMessageContaining("命名空间");
        verifyNoInteractions(gateway);
    }

    @Test void tenantUsageRequiresCertificateWorkloadAndPodReadPermissions() {
        when(allocations.selectByTenantClusterNs("t", "c", "demo")).thenReturn(mock(PlatformTenantNamespace.class));
        for (String right : List.of("tenant:workload:list", "tenant:pod:list")) {
            login(List.of(), "t", "tenant:certificate:read", right);
            assertThatThrownBy(() -> tenant.usages(USAGES)).hasMessageContaining("工作负载和 Pod");
        }
        login(List.of(), "t", "tenant:workload:list", "tenant:pod:list");
        assertThatThrownBy(() -> tenant.usages(USAGES)).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(gateway);
    }

    @Test void endpointsUseFixedUpstreamPathsAndRestrictIssuerAndPolicyToPlatform() throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(cluster, tenant).build();
        login(List.of("admin"), "", "platform:cluster:manage");
        cluster.read(new Query("c", "platform-system"));
        for (boolean platform : List.of(true, false)) {
            if (!platform) {
                verifyNoInteractions(allocations);
                login(List.of(), "t", "tenant:certificate:read", "tenant:certificate:manage",
                        "tenant:workload:list", "tenant:pod:list");
                when(allocations.selectByTenantClusterNs("t", "c", "demo")).thenReturn(mock(PlatformTenantNamespace.class));
            }
            String path = platform ? "/cluster/certificates" : "/certificates";
            String upstream = platform ? "/components/certificates" : "/certificates";
            for (Map.Entry<String, ManagedTlsCertificate.Scoped> entry : Map.<String, Scoped>of("", QUERY, "/usages", USAGES, "/issue", ISSUE, "/update", ISSUE,
                    "/renew", ACTION, "/delete", ACTION, "/issuer", ISSUER, "/policy", POLICY).entrySet()) {
                String suffix = entry.getKey();
                MockHttpServletRequestBuilder request = post(path + suffix).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(entry.getValue()));
                if (!platform && List.of("/issuer", "/policy").contains(suffix)) {
                    mvc.perform(request).andExpect(status().isNotFound());
                } else {
                    mvc.perform(request).andExpect(status().isOk());
                    verify(gateway).exchange(eq(HttpMethod.POST), eq(upstream + suffix), isNull(), eq(entry.getValue()), any());
                }
            }
        }
        verify(allocations, times(6)).selectByTenantClusterNs("t", "c", "demo");
        verify(gateway, times(2)).listResponseType(Usage.class);
    }

    @Test void issuanceAuditResolvesRecordNameClusterAndNamespace() throws Exception {
        Method method = TenantCertificateController.class.getMethod("issue", Issue.class);
        Auditable audit = method.getAnnotation(Auditable.class);
        ProceedingJoinPoint call = mock(ProceedingJoinPoint.class);
        MethodSignature signature = mock(MethodSignature.class);
        when(call.getSignature()).thenReturn(signature);
        when(signature.getMethod()).thenReturn(method);
        when(call.getArgs()).thenReturn(new Object[]{ISSUE});
        AuditTargetResolver resolver = new AuditTargetResolver();
        assertThat(audit.action()).isEqualTo(AuditAction.CERTIFICATE_ISSUE);
        assertThat(resolver.resolveTarget(call, audit.target())).isEqualTo("web");
        assertThat(resolver.resolveScope(call, audit.scope())).isEqualTo(new AuditTargetResolver.Scope(null, "c", "demo"));
    }
}
