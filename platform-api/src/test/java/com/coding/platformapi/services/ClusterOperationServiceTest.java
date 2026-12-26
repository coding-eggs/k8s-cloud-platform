package com.coding.platformapi.services;

import com.coding.common.audit.AuditTargetResolver;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.models.system.TokenUserInfo;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 准入操作必须先校验平台管理员，审计在失败时保留请求动作，成功时记录实际变更。 */
class ClusterOperationServiceTest {
    private final AuthContext auth = mock(AuthContext.class);
    private final ClusterService clusters = mock(ClusterService.class);
    private final ClusterOperationService service = new ClusterOperationService(auth, clusters,
            mock(ClusterComponentService.class), mock(ComponentInstallService.class));
    private final AuditTargetResolver.Scope scope = new AuditTargetResolver.Scope(null, "c1", null);
    private final NativeAdmissionDTO.Request policy = new NativeAdmissionDTO.Request("c1",
            NativeAdmissionDTO.Kind.ValidatingAdmissionPolicy, NativeAdmissionDTO.Action.DELETE,
            "policy", null, null, null, null, null);
    private final AdmissionWebhookDTO.Request webhook = new AdmissionWebhookDTO.Request("c1",
            "validating", "hooks", "sample", null, null, AdmissionWebhookDTO.Action.PAUSE, null, null, null);

    @Test
    void missingIdentityAndOtherPlatformRolesCannotPreviewOrChangeAdmission() {
        try (MockedStatic<AuditTargetResolver> audit = mockStatic(AuditTargetResolver.class)) {
            assertDenied(() -> service.previewPolicy(policy));
            asPlatformRole("viewer");
            assertDenied(() -> service.previewPolicy(policy));
            assertDenied(() -> service.changePolicy(policy));
            assertDenied(() -> service.changeWebhook(webhook));
            audit.verifyNoInteractions();
            verifyNoInteractions(clusters);
        }
    }

    @Test
    void adminCanPreviewAndChangePolicyWithClusterScope() {
        asPlatformRole("admin");
        try (MockedStatic<AuditTargetResolver> audit = mockStatic(AuditTargetResolver.class)) {
            service.previewPolicy(policy);
            verify(clusters).previewPolicy(policy);
            audit.verifyNoInteractions();
            service.changePolicy(policy);
            verify(clusters).changePolicy(policy);
            audit.verify(() -> AuditTargetResolver.setResolvedTarget("DELETE ValidatingAdmissionPolicy/policy", scope));
        }
    }

    @Test
    void successfulWebhookChangeReplacesRequestActionWithActualChange() {
        asPlatformRole("admin");
        when(clusters.changeWebhook(webhook)).thenReturn("paused");
        try (MockedStatic<AuditTargetResolver> audit = mockStatic(AuditTargetResolver.class)) {
            service.changeWebhook(webhook);
            audit.verify(() -> AuditTargetResolver.setResolvedTarget("PAUSE validating/hooks/sample", scope));
            audit.verify(() -> AuditTargetResolver.setResolvedTarget("paused validating/hooks/sample", scope));
        }
    }

    @Test
    void failedWebhookChangeKeepsOriginalAuditTargetAndPropagatesFailure() {
        asPlatformRole("admin");
        CloudPlatformException failure = new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        when(clusters.changeWebhook(webhook)).thenThrow(failure);
        try (MockedStatic<AuditTargetResolver> audit = mockStatic(AuditTargetResolver.class)) {
            assertThatThrownBy(() -> service.changeWebhook(webhook)).isSameAs(failure);
            audit.verify(() -> AuditTargetResolver.setResolvedTarget("PAUSE validating/hooks/sample", scope));
            audit.verifyNoMoreInteractions();
        }
    }

    private void asPlatformRole(String role) {
        TokenUserInfo user = new TokenUserInfo();
        user.setPlatformRoles(List.of(role));
        when(auth.current()).thenReturn(user);
    }

    private static void assertDenied(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(CloudPlatformException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
    }
}
