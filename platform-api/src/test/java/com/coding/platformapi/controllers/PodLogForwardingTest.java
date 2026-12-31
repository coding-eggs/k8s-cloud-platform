package com.coding.platformapi.controllers;

import com.coding.platformapi.k8s.K8sNodeClient;
import com.coding.platformapi.k8s.K8sPodClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.services.NodeService;
import com.coding.platformapi.services.PodService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.OutputStream;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过两个 HTTP 入口验证“上一次”选择、日志游标及各自的资源范围一直传到执行面。 */
class PodLogForwardingTest {
    private final K8sServerGateway gateway = mock(K8sServerGateway.class);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(
            new PodController(new PodService(null, new K8sPodClient(gateway)), null),
            new NodeController(new NodeService(null, new K8sNodeClient(gateway)), null)).build();

    @ParameterizedTest
    @ValueSource(strings = {"/pods/api/logs", "/nodes/node/pods/shop/api/logs"})
    void previousInstanceIsForwardedWithSnapshotAndOriginalScope(String path) throws Exception {
        mvc.perform(get(path).param("clusterId", "c").param("namespace", "shop").param("tenantId", "t")
                        .param("previous", "true").param("container", "web").param("tailLines", "20"))
                .andExpect(status().isOk());

        Map<String, String> expected = path.startsWith("/nodes/")
                ? Map.of("clusterId", "c", "container", "web", "previous", "true", "tailLines", "20")
                : Map.of("clusterId", "c", "namespace", "shop", "tenantId", "t",
                         "container", "web", "previous", "true", "tailLines", "20");
        verify(gateway).streamGet(eq(path), eq(expected), any(OutputStream.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "?previous=false"})
    void currentInstanceKeepsCursorPriority(String query) throws Exception {
        mvc.perform(get("/pods/api/logs" + query).param("tenantId", "t").param("namespace", "shop")
                        .param("clusterId", "c").param("sinceTime", "now").param("tailLines", "20"))
                .andExpect(status().isOk());
        verify(gateway).streamGet(eq("/pods/api/logs"),
                eq(Map.of("clusterId", "c", "tenantId", "t", "namespace", "shop", "sinceTime", "now")),
                any(OutputStream.class));
    }
}
