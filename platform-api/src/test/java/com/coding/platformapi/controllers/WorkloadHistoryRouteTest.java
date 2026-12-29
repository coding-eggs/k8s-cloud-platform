package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.models.k8s.dto.WorkloadRevisionDTO;
import com.coding.platformapi.configs.GlobalExceptionHandler;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.k8s.K8sWorkloadClient;
import com.coding.platformapi.services.WorkloadService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 经过真实 Controller、Service 和 Client 核对读写参数，避免中间层丢掉资源身份或租户范围。 */
class WorkloadHistoryRouteTest {
    private static final String HISTORY = "/workloads/web/revisions";
    private static final String ROLLBACK = "/workloads/web/rollback";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final K8sServerGateway gateway = mock();
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        WorkloadService service = new WorkloadService(mock(), new K8sWorkloadClient(gateway),
                mock(), mock(), mock(), mock());
        mvc = MockMvcBuilders.standaloneSetup(new WorkloadController(service, mock()))
                .setControllerAdvice(new GlobalExceptionHandler()).build();
    }

    @ParameterizedTest
    @ValueSource(strings = {"deployment", "statefulset", "daemonset"})
    void historyAndRollbackPassTheSameIdentity(String kind) throws Exception {
        WorkloadRevisionDTO item = new WorkloadRevisionDTO();
        item.setRevision(2L);
        when(gateway.exchange(eq(HttpMethod.GET), eq(HISTORY), anyMap(), isNull(), isNull()))
                .thenReturn(List.of(item));
        when(gateway.exchange(eq(HttpMethod.POST), eq(ROLLBACK), anyMap(), anyMap(), isNull()))
                .thenReturn(new WorkloadDTO());

        mvc.perform(get(HISTORY).param("tenantId", "t").param("clusterId", "c").param("namespace", "ns")
                        .param("kind", kind).param("uid", "uid-a"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].revision").value(2));
        verify(gateway).listResponseType(WorkloadRevisionDTO.class);
        verify(gateway).exchange(HttpMethod.GET, HISTORY, Map.of("tenantId", "t", "clusterId", "c",
                "namespace", "ns", "kind", kind, "uid", "uid-a"), null, null);

        mvc.perform(post(ROLLBACK).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(
                        Map.of("tenantId", "t", "clusterId", "c", "namespace", "ns", "kind", kind,
                                "uid", "uid-a", "revision", 2))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200));
        verify(gateway).responseType(WorkloadDTO.class);
        verify(gateway).exchange(HttpMethod.POST, ROLLBACK, Map.of("tenantId", "t", "clusterId", "c"),
                Map.of("namespace", "ns", "kind", kind, "uid", "uid-a", "revision", 2L), null);
    }

    /** 平台模式仍可省略租户，回滚参数不能被拼进租户上下文。 */
    @Test
    void platformContextDoesNotInventATenant() throws Exception {
        mvc.perform(post(ROLLBACK).contentType(MediaType.APPLICATION_JSON).content("""
                {"clusterId":"c","namespace":"ns","kind":"deployment","uid":"uid-a","revision":5}
                """)).andExpect(status().isOk());
        verify(gateway).exchange(HttpMethod.POST, ROLLBACK, Map.of("clusterId", "c"),
                Map.of("namespace", "ns", "kind", "deployment", "uid", "uid-a", "revision", 5L), null);
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "job", "deployment"})
    void invalidKindOrEmptyUidStopsBeforeTheClient(String kind) throws Exception {
        String uid = "deployment".equals(kind) ? " " : "uid-a";
        mvc.perform(get(HISTORY).param("clusterId", "c").param("namespace", "ns")
                        .param("kind", kind).param("uid", uid))
                .andExpect(jsonPath("$.code").value(1004));
        mvc.perform(post(ROLLBACK).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(
                        Map.of("clusterId", "c", "namespace", "ns", "kind", kind, "uid", uid, "revision", 2))))
                .andExpect(jsonPath("$.code").value(1004));
        verifyNoInteractions(gateway);
    }

    /** 缺少对象身份的旧请求必须拒绝，不能再按名称查找第一个控制器。 */
    @Test
    void nameOnlyRequestsCannotReachTheCluster() throws Exception {
        mvc.perform(get(HISTORY).param("clusterId", "c").param("namespace", "ns"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(1005));
        mvc.perform(post(ROLLBACK).contentType(MediaType.APPLICATION_JSON).content("""
                {"clusterId":"c","namespace":"ns","revision":2}
                """)).andExpect(jsonPath("$.code").value(1004));
        verifyNoInteractions(gateway);
    }
}
