package com.coding.k8sserver.controllers.gateway;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.k8s.dto.GatewayClassDTO;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/** 验证网关类引用候选项的查询路径。 */
class GatewayClassRefsTest {
    @Test
    @SuppressWarnings("unchecked")
    void candidatesUseDedicatedRouteWithoutManagementFields() throws Exception {
        KubernetesOperationsFactory factory = mock(KubernetesOperationsFactory.class);
        ResourceAccessResolver resolver = mock(ResourceAccessResolver.class);
        ClusterOperations<GatewayClassDTO> ops = mock(ClusterOperations.class);
        when(factory.<GatewayClassDTO>getClusterOperation(ResourceType.GATEWAY_CLASS, "c")).thenReturn(ops);
        GatewayClassDTO source = new GatewayClassDTO();
        source.setName("istio");
        source.setControllerName("controller");
        source.setLabels(Map.of("private", "data"));
        source.setParametersRef(new GatewayClassDTO.ParametersRef());
        when(ops.list(null, null)).thenReturn(List.of(source));
        GatewayClassRefsController refs = new GatewayClassRefsController(factory, resolver);
        GatewayClassController admin = new GatewayClassController(factory, resolver);
        assertThat(admin.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThat(refs.accessBoundary()).isEqualTo(AccessBoundary.UPSTREAM);
        MockMvcBuilders.standaloneSetup(refs, admin).build()
                .perform(post("/gatewayclasses/refs").param("clusterId", "c"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].name").value("istio"))
                .andExpect(jsonPath("$.data[0].controllerName").value("controller"))
                .andExpect(jsonPath("$.data[0].parametersRef").doesNotExist())
                .andExpect(jsonPath("$.data[0].labels").doesNotExist());
        verify(resolver).assertClusterAccess("c");
    }
}
