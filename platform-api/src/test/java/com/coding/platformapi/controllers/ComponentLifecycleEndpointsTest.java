package com.coding.platformapi.controllers;

import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.data.models.system.UserTenantInfo;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentUninstallPreview;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.security.AuthContext;
import com.coding.common.exception.EnumResponseType;
import com.coding.platformapi.configs.GlobalExceptionHandler;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.ClusterOperationService;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.ComponentInstallService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 用真实的操作编排服务验证组件端点的权限、操作人及进度查询条件。 */
class ComponentLifecycleEndpointsTest {

    private final ComponentInstallService service = mock(ComponentInstallService.class);
    private final AuthContext auth = mock(AuthContext.class);

    @BeforeEach
    void currentUser() {
        TokenUserInfo me = new TokenUserInfo();
        me.setUsername("admin");
        when(auth.current()).thenReturn(me);
    }

    private MockMvc mvc() {
        ClusterController controller = new ClusterController();
        ReflectionTestUtils.setField(controller, "componentInstallService", service);
        ReflectionTestUtils.setField(controller, "operations", new ClusterOperationService(
                auth, mock(ClusterService.class), mock(ClusterComponentService.class), service));
        return MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @Test
    void applyDelegatesAndReturnsOperationId() throws Exception {
        when(service.apply(any(ComponentApplyRequest.class), eq("admin"))).thenReturn(42L);

        mvc().perform(post("/cluster/components/apply").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"metrics-server\",\"action\":\"INSTALL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data").value(42));

        verify(service).apply(any(ComponentApplyRequest.class), eq("admin"));
    }

    @Test
    void operationGetReadsById() throws Exception {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setId(7L);
        op.setStatus("RUNNING");
        when(service.get(7L)).thenReturn(op);

        mvc().perform(post("/cluster/components/operations/get").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"operationId\":7,\"clusterId\":\"c1\",\"componentCode\":\"metrics-server\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("RUNNING"));

        verify(service).get(7L);
        verifyNoMoreInteractions(service);
    }

    @Test
    void missingOperationIdReadsLatestSuccessfulOperation() throws Exception {
        mvc().perform(post("/cluster/components/operations/get").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"metrics-server\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.SUCCESS.getCode()));

        verify(service).latest("c1", "metrics-server");
        verifyNoMoreInteractions(service);
    }

    /** 用户名为 admin 不能代替平台管理员角色。 */
    @Test
    void longhornRequiresPlatformAdminForBothPreflightAndApply() throws Exception {
        MockMvc client = mvc();
        client.perform(post("/cluster/components/longhorn/preflight").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
        client.perform(post("/cluster/components/apply").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"longhorn\",\"action\":\"INSTALL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
        verifyNoInteractions(service);
    }

    @Test
    void uninstallPreviewAndSubmissionBothRequireAdminEvenForOtherComponents() throws Exception {
        MockMvc client = mvc();
        client.perform(post("/cluster/components/uninstall/preflight").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"longhorn\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
        client.perform(post("/cluster/components/apply").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"metrics-server\",\"action\":\"UNINSTALL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
        verifyNoInteractions(service);
    }

    @Test
    void uninstallPreviewOnlyReturnsTheConfirmedPublicScopeToAPlatformAdministrator() throws Exception {
        TokenUserInfo admin = new TokenUserInfo();
        admin.setUsername("alice");
        admin.setPlatformRoles(List.of("admin"));
        when(auth.current()).thenReturn(admin);
        ComponentUninstallPreview.Query query = new ComponentUninstallPreview.Query("c1", "longhorn");
        when(service.uninstallPreflight(query)).thenReturn(new ComponentUninstallPreview("c1", "业务集群", "longhorn",
                List.of(LonghornPlan.UNINSTALL_TARGET), "移除驱动", "保留磁盘", LonghornPlan.RELEASE,
                "b".repeat(64), null));
        MockMvc client = mvc();
        client.perform(post("/cluster/components/uninstall/preflight").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"longhorn\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.clusterName").value("业务集群"))
                .andExpect(jsonPath("$.data.releases[0].namespace").value("longhorn-system"))
                .andExpect(jsonPath("$.data.confirmRelease").value("platform-longhorn"))
                .andExpect(jsonPath("$.data.revision").value("b".repeat(64)))
                .andExpect(jsonPath("$.data.releases[0].values").doesNotExist());

        admin.setTenantInfo(mock(UserTenantInfo.class));
        client.perform(post("/cluster/components/uninstall/preflight").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"longhorn\"}"))
                .andExpect(jsonPath("$.code").value(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
        client.perform(post("/cluster/components/apply").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"longhorn\",\"action\":\"UNINSTALL\"}"))
                .andExpect(jsonPath("$.code").value(EnumResponseType.NON_AUTH_ENTRY_POINT.getCode()));
        verify(service).uninstallPreflight(query);
        verifyNoMoreInteractions(service);
    }

    @Test
    void longhornWithAdminRoleUsesTheActualOperator() throws Exception {
        TokenUserInfo operator = new TokenUserInfo();
        operator.setPlatformRoles(List.of("admin"));
        operator.setUsername("alice");
        when(auth.current()).thenReturn(operator);
        mvc().perform(post("/cluster/components/apply").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\",\"componentCode\":\"longhorn\",\"action\":\"INSTALL\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.SUCCESS.getCode()));
        verify(service).apply(any(ComponentApplyRequest.class), eq("alice"));
    }

    @Test
    void abandonKeepsFallbackWhenNoOperatorIsAvailable() throws Exception {
        when(auth.current()).thenReturn(null);
        mvc().perform(post("/cluster/components/operations/7/abandon"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(EnumResponseType.SUCCESS.getCode()));
        verify(service).abandon(7L, "unknown");
    }

    @Test
    void operationListReturnsLatestPerComponent() throws Exception {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setComponentCode("metrics-server");
        op.setStatus("SUCCESS");
        when(service.latestByCluster("c1")).thenReturn(List.of(op));

        mvc().perform(post("/cluster/components/operations/list").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"clusterId\":\"c1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].componentCode").value("metrics-server"));

        verify(service).latestByCluster("c1");
    }
}
