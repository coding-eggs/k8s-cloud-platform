package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.NodeDrainResultDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.core.CoreV1NodeOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodListBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudgetBuilder;
import io.fabric8.kubernetes.api.model.policy.v1.PodDisruptionBudgetListBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.contains;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过原始 HTTP 请求和本地 Kubernetes API 核对预览、实际驱逐及删除条件。 */
class NodeDrainControllerTest {
    private static final String PODS = "/api/v1/namespaces/shop/pods/";
    private static final String PREVIEW = "/nodes/drain-preview";
    private static final String DRAIN = "/nodes/drain";
    private static final String BOTH = """
            {"clusterId":"c","name":"node","force":true,"deleteEmptyDir":true}
            """;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ResourceAccessResolver access = mock();
    private final KubernetesOperationsFactory factory = mock();
    private final NodeController controller = new NodeController(factory, access, mock(KubernetesClientFactory.class));
    private KubernetesApiFixture api;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        api = new KubernetesApiFixture();
        // 本地 API 固定返回同一类 429，缩短测试客户端的退避间隔，保留重试后的真实错误解析。
        api.client.getConfiguration().setRequestRetryBackoffInterval(1);
        when(factory.getNodeOperation("c")).thenReturn(new CoreV1NodeOperations(api.client, new CoreV1NodeConverter()));
        mvc = MockMvcBuilders.standaloneSetup(controller).build();
        api.get("/api/v1/nodes/node", new NodeBuilder().withNewMetadata().withName("node").endMetadata().build());
        // 只有带 protected 标签的 Pod 会匹配这个已无剩余额度的预算。
        api.get("/apis/policy/v1/namespaces/shop/poddisruptionbudgets", new PodDisruptionBudgetListBuilder()
                .withItems(new PodDisruptionBudgetBuilder().withNewMetadata().withName("guard").withGeneration(1L)
                        .endMetadata().withNewSpec().withNewSelector().addToMatchLabels("protected", "yes")
                        .endSelector().endSpec().withNewStatus().withObservedGeneration(1L)
                        .withDisruptionsAllowed(0).endStatus().build()).build());
    }

    @AfterEach
    void close() {
        api.close();
    }

    /** 分开观测两个开关，避免只测全开和全关时漏掉参数互换。省略字段和显式 null 都应关闭对应选项。 */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            {"clusterId":"c","name":"node","deleteEmptyDir":false,"force":false} | SKIP  | PDB_BLOCK
            {"clusterId":"c","name":"node","deleteEmptyDir":true,"force":false}  | EVICT | PDB_BLOCK
            {"clusterId":"c","name":"node","deleteEmptyDir":false,"force":true}  | SKIP  | FORCE_DELETE
            {"clusterId":"c","name":"node","deleteEmptyDir":true,"force":true}   | EVICT | FORCE_DELETE
            {"clusterId":"c","name":"node"}                                      | SKIP  | PDB_BLOCK
            {"clusterId":"c","name":"node","deleteEmptyDir":null,"force":null}   | SKIP  | PDB_BLOCK
            {"clusterId":"c","name":"node","deleteEmptyDir":null,"force":true}   | SKIP  | FORCE_DELETE
            {"clusterId":"c","name":"node","deleteEmptyDir":true,"force":null}   | EVICT | PDB_BLOCK
            """)
    void previewAndDrainHonorEachOption(String body, String scratchAction, String budgetAction) throws Exception {
        Pod scratch = new PodBuilder(managed("scratch")).editSpec().addNewVolume().withName("cache")
                .withNewEmptyDir().endEmptyDir().endVolume().endSpec().build();
        Pod guarded = new PodBuilder(managed("guarded")).editMetadata().addToLabels("protected", "yes")
                .endMetadata().build();
        api.get("/api/v1/pods", new PodListBuilder().withItems(scratch, guarded).build());
        api.post(PODS + "scratch/eviction", Map.of());
        // 只有带 DisruptionBudget 原因的 429 才允许进入带前置条件的删除分支。
        api.write("POST", PODS + "guarded/eviction", 429, new StatusBuilder().withCode(429)
                .withNewDetails().addNewCause().withReason("DisruptionBudget").endCause().endDetails().build());
        api.write("DELETE", PODS + "guarded", 200, Map.of());

        mvc.perform(post(PREVIEW).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workloads[*].pods[?(@.name=='scratch')].action", contains(scratchAction)))
                .andExpect(jsonPath("$.data.workloads[*].pods[?(@.name=='guarded')].action", contains(budgetAction)));
        assertUntouched("scratch");
        assertUntouched("guarded");

        // 使用与预览相同的请求体，分别核对实际集群请求和对调用方报告的结果。
        NodeDrainResultDTO result = drain(body);
        if ("SKIP".equals(scratchAction)) {
            assertUntouched("scratch");
            assertThat(result.getSkipped()).containsExactly("shop/scratch: 含 emptyDir 临时数据");
            assertThat(result.getEvicted()).doesNotContain("shop/scratch");
        } else {
            assertThat(api.posted(PODS + "scratch/eviction")).isNotNull();
            assertThat(api.written("DELETE", PODS + "scratch")).isNull();
            assertThat(result.getEvicted()).contains("shop/scratch");
            assertThat(result.getSkipped()).isEmpty();
        }
        assertIdentity(api.posted(PODS + "guarded/eviction"), "/deleteOptions/preconditions");
        if ("FORCE_DELETE".equals(budgetAction)) {
            assertIdentity(api.written("DELETE", PODS + "guarded"), "/preconditions");
            assertThat(result.getEvicted()).contains("shop/guarded");
            assertThat(result.getErrors()).isEmpty();
        } else {
            assertThat(api.written("DELETE", PODS + "guarded")).isNull();
            assertThat(result.getEvicted()).doesNotContain("shop/guarded");
            assertThat(result.getErrors()).containsExactly("shop/guarded: 受到 Pod 中断预算限制");
        }
        verify(access, times(2)).assertClusterAccess("c");
    }

    /** 同时开启两个选项也不能越过受保护 Pod 的跳过规则，普通限流只记为失败。 */
    @Test
    void bothOptionsStillRespectSkipRulesAndRateLimits() throws Exception {
        Pod daemon = new PodBuilder(managed("daemon")).editMetadata().editFirstOwnerReference()
                .withKind("DaemonSet").endOwnerReference().endMetadata().build();
        Pod mirror = new PodBuilder(managed("mirror")).editMetadata().addToAnnotations("kubernetes.io/config.mirror", "m")
                .endMetadata().build();
        Pod orphan = new PodBuilder(managed("orphan")).editMetadata().withOwnerReferences(List.of()).endMetadata().build();
        api.get("/api/v1/pods", new PodListBuilder().withItems(daemon, mirror, orphan, managed("limited")).build());
        api.write("POST", PODS + "limited/eviction", 429, new StatusBuilder().withCode(429).build());

        mvc.perform(post(PREVIEW).contentType(MediaType.APPLICATION_JSON).content(BOTH))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.workloads[*].pods[?(@.action=='SKIP')].name",
                        contains("daemon", "mirror", "orphan")));
        NodeDrainResultDTO result = drain(BOTH);
        assertThat(result.getSkipped()).hasSize(3);
        assertThat(result.getEvicted()).isEmpty();
        assertThat(result.getErrors()).singleElement().asString().contains("shop/limited", "429").doesNotContain("预算");
        assertThat(api.posted(PODS + "limited/eviction")).isNotNull();
        assertThat(api.written("DELETE", PODS + "limited")).isNull();
        for (String name : List.of("daemon", "mirror", "orphan")) {
            assertUntouched(name);
        }
    }

    /** 集群校验失败时，两个入口都必须在获取节点操作对象前停止。 */
    @ParameterizedTest
    @ValueSource(strings = {PREVIEW, DRAIN})
    void rejectedClusterStopsBeforeNodeLookup(String path) {
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        IllegalStateException denied = new IllegalStateException("cluster denied");
        doThrow(denied).when(access).assertClusterAccess("c");
        assertThatThrownBy(() -> mvc.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(BOTH)))
                .hasRootCause(denied);
        verifyNoInteractions(factory);
    }

    private NodeDrainResultDTO drain(String body) throws Exception {
        byte[] payload = mvc.perform(post(DRAIN).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        return JSON.treeToValue(JSON.readTree(payload).get("data"), NodeDrainResultDTO.class);
    }

    private void assertUntouched(String name) {
        assertThat(api.posted(PODS + name + "/eviction")).isNull();
        assertThat(api.written("DELETE", PODS + name)).isNull();
    }

    private static void assertIdentity(String body, String pointer) {
        assertThat(body).isNotNull();
        JsonNode conditions = JSON.readTree(body).at(pointer);
        assertThat(conditions.get("uid").asString()).isEqualTo("guarded-uid");
        assertThat(conditions.get("resourceVersion").asString()).isEqualTo("14");
    }

    private static Pod managed(String name) {
        return new PodBuilder().withNewMetadata().withNamespace("shop").withName(name)
                .withUid(name + "-uid").withResourceVersion("14").addNewOwnerReference()
                .withKind("Job").withName("batch").withController(true).endOwnerReference()
                .endMetadata().withNewSpec().endSpec().withNewStatus().withPhase("Running")
                .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build();
    }
}
