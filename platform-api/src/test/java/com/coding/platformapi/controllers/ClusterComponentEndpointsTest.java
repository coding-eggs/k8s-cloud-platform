package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.ClusterOperationService;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.ComponentInstallService;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.oas.models.media.Schema;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 三条组件端点的<b>路径与委托</b>。端点很薄，但路径写错只有
 * {@code PermissionCrossCheckRunner} 在真启动时才会兜住 —— 单测里先把这一格钉住。
 *
 * <p>三个端点的权限定义见 {@code platform-data/src/main/resources/db/install.sql}。
 * {@code /cluster/components} 与 {@code /cluster/components/refresh} 是
 * {@code platform:cluster:manage}；{@code /cluster/component-flags} <b>两行同一路径</b>
 * （管理员 + 租户只读码），少一行租户就吃 403。
 */
class ClusterComponentEndpointsTest {

    private final ClusterComponentService svc = mock(ClusterComponentService.class);
    private final ComponentInstallService installs = mock(ComponentInstallService.class);

    private MockMvc mvc() {
        ClusterController controller = new ClusterController();
        ReflectionTestUtils.setField(controller, "componentService", svc);
        ReflectionTestUtils.setField(controller, "operations", new ClusterOperationService(
                mock(AuthContext.class), mock(ClusterService.class), svc, installs));
        return MockMvcBuilders.standaloneSetup(controller).build();
    }

    @Test
    void theFullProjectionPathDelegates() throws Exception {
        ComponentStatusDTO s = new ComponentStatusDTO();
        s.setCode("metrics-server");
        s.setState("NOT_INSTALLED");
        s.setSupportedActions(List.of(ComponentAction.INSTALL, ComponentAction.UPGRADE, ComponentAction.EDIT));
        when(svc.adminStatus("c1")).thenReturn(List.of(s, new ComponentStatusDTO()));
        when(installs.platformImageSource("c1")).thenReturn(new ImageRegistryService.PlatformSource(
                "管理集群 Harbor", new HarborInstallLocator.Gate(null, "Harbor 部分就绪")));

        mvc().perform(post("/cluster/components").contentType("application/json")
                        .content("{\"clusterId\":\"c1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].code").value("metrics-server"))
                .andExpect(jsonPath("$.data[0].state").value("NOT_INSTALLED"))
                .andExpect(jsonPath("$.data[0].supportedActions", contains("INSTALL", "UPGRADE", "EDIT")))
                .andExpect(jsonPath("$.data[1].supportedActions").isArray())
                .andExpect(jsonPath("$.data[1].supportedActions").isEmpty())
                .andExpect(jsonPath("$.data[0].platformImageIssue").doesNotExist())
                .andExpect(jsonPath("$.data[0].platformImageSource").value("管理集群 Harbor"))
                .andExpect(jsonPath("$.data[0].platformImageWarning").value("Harbor 部分就绪"))
                .andExpect(jsonPath("$.data[1].platformImageWarning").value("Harbor 部分就绪"));

        verify(svc).adminStatus("c1");
        verify(installs).platformImageSource("c1");
    }

    /** 请求与状态使用相同的操作编码。执行面不接受仅在 API 记账的复用操作。 */
    @Test
    void actionSchemasKeepTheWireContract() {
        ModelConverters converters = new ModelConverters();
        Schema<?> request = converters.read(ComponentApplyRequest.class).get("ComponentApplyRequest");
        Schema<?> status = converters.read(ComponentStatusDTO.class).get("ComponentStatusDTO");
        Schema<?> execution = converters.read(ComponentInstallRequestDTO.class).get("ComponentInstallRequestDTO");
        List<String> actions = List.of("INSTALL", "UPGRADE", "EDIT", "REUSE", "UNINSTALL");
        assertThat(request.getProperties().get("action").getEnum()).isEqualTo(actions);
        assertThat(status.getProperties().get("supportedActions").getItems().getEnum()).isEqualTo(actions);
        assertThat(execution.getProperties()).containsOnlyKeys("clusterId", "componentCode", "action", "releases");
        assertThat(execution.getProperties().get("action").getEnum())
                .isEqualTo(List.of("INSTALL", "UPGRADE", "EDIT", "UNINSTALL"));
    }

    @Test
    void theFlagsPathDelegates() throws Exception {
        when(svc.flags("c1")).thenReturn(Map.of(
                "ci", new ComponentFlagDTO(false, "缺 Tekton Pipelines", List.of("Tekton Pipelines")),
                "network", new ComponentFlagDTO(true, null, List.of(), "Calico 节点代理未完全就绪")));

        mvc().perform(post("/cluster/component-flags").contentType("application/json")
                        .content("{\"clusterId\":\"c1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.ci.available").value(false))
                .andExpect(jsonPath("$.data.ci.supportedActions").doesNotExist())
                .andExpect(jsonPath("$.data.ci.missing[0]").value("Tekton Pipelines"))
                .andExpect(jsonPath("$.data.network.available").value(true))
                .andExpect(jsonPath("$.data.network.reason").doesNotExist())
                .andExpect(jsonPath("$.data.network.warning").value("Calico 节点代理未完全就绪"));

        verify(svc).flags("c1");
    }

    @Test
    void theRefreshPathDelegates() throws Exception {
        when(svc.refresh("c1")).thenReturn(List.of("version", "containerRuntime"));
        mvc().perform(post("/cluster/components/refresh").contentType("application/json")
                        .content("{\"clusterId\":\"c1\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0]").value("version"))
                .andExpect(jsonPath("$.data[1]").value("containerRuntime"));

        verify(svc).refresh("c1");
    }
}
