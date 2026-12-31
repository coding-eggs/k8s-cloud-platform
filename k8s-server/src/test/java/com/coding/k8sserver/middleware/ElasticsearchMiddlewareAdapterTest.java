package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证 Elasticsearch 实例配置到中间件资源定义的映射。 */
class ElasticsearchMiddlewareAdapterTest {

    private final ElasticsearchMiddlewareAdapter adapter = new ElasticsearchMiddlewareAdapter();

    private MiddlewareCreateRequestDTO req(int replicas) {
        MiddlewareCreateRequestDTO r = new MiddlewareCreateRequestDTO();
        r.setInstanceId("mwi_1");
        r.setClusterId("c1");
        r.setCode("elasticsearch");
        r.setMode("CLUSTER");
        r.setNamespace("demo");
        r.setName("mw-es-abc12345");
        r.setReplicas(replicas);
        r.setCpuRequest("500m");
        r.setCpuLimit("2");
        r.setMemoryRequest("2Gi");
        r.setMemoryLimit("4Gi");
        r.setStorageSize("30Gi");
        return r;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> spec(GenericKubernetesResource res) {
        return (Map<String, Object>) res.getAdditionalProperties().get("spec");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> nodeSet(GenericKubernetesResource res) {
        return ((List<Map<String, Object>>) spec(res).get("nodeSets")).get(0);
    }

    @Test
    void buildsSingleNodeSetWithVersionAndStorage() {
        GenericKubernetesResource res = adapter.buildCreate(req(3)).get(0).resource();

        assertThat(res.getApiVersion()).isEqualTo("elasticsearch.k8s.elastic.co/v1");
        assertThat(res.getKind()).isEqualTo("Elasticsearch");
        assertThat(spec(res)).containsEntry("version", "9.5.0");
        assertThat(nodeSet(res)).containsEntry("count", 3);
        @SuppressWarnings("unchecked")
        Map<String, Object> claim =
                (Map<String, Object>) ((List<Map<String, Object>>) nodeSet(res).get("volumeClaimTemplates")).get(0);
        assertThat(((Map<String, Object>) claim.get("spec")).get("accessModes")).isEqualTo(List.of("ReadWriteOnce"));
    }

    @Test
    void explicitVersionIsHonoured() {
        MiddlewareCreateRequestDTO r = req(1);
        r.setVersion("9.4.2");

        assertThat(spec(adapter.buildCreate(r).get(0).resource())).containsEntry("version", "9.4.2");
    }

    @Test
    void mmapIsDisabledToAvoidHostTuning() {
        @SuppressWarnings("unchecked")
        Map<String, Object> config =
                (Map<String, Object>) nodeSet(adapter.buildCreate(req(1)).get(0).resource()).get("config");
        assertThat(config).containsEntry("node.store.allow_mmap", false);
    }

    @Test
    void scaleChangesCountAndResources() {
        GenericKubernetesResource live = adapter.buildCreate(req(1)).get(0).resource();
        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setReplicas(3);
        scale.setCpuRequest("1");
        scale.setMemoryRequest("4Gi");

        adapter.applyScale(live, ElasticsearchMiddlewareAdapter.CRD, scale);

        assertThat(nodeSet(live)).containsEntry("count", 3);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> containers = (List<Map<String, Object>>) ((Map<String, Object>) ((Map<String, Object>)
                nodeSet(live).get("podTemplate")).get("spec")).get("containers");
        assertThat((Map<String, Object>) containers.get(0).get("resources")).isNotNull();
    }

    @Test
    void usesEckGeneratedCredentials() {
        assertThat(adapter.usesPlatformPassword()).isFalse();
    }

    @Test
    void desiredPodsFollowNodeSetCount() {
        GenericKubernetesResource res = adapter.buildCreate(req(3)).get(0).resource();

        assertThat(adapter.desiredPods(res, "Elasticsearch")).isEqualTo(3);
    }

    @Test
    void kibanaUsesTheSameRegistryAsElasticsearch() {
        MiddlewareCreateRequestDTO r = req(1);
        r.setKibana(true);
        r.setImageRegistryHost("harbor.example");
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(r);
        assertThat(spec(out.get(0).resource())).containsEntry("image",
                "harbor.example/docker.elastic.co/elasticsearch/elasticsearch:9.5.0");
        assertThat(spec(out.get(1).resource())).containsEntry("image",
                "harbor.example/docker.elastic.co/kibana/kibana:9.5.0");
    }

    @Test
    void kibanaToggleAddsASecondCrPointingAtTheInstance() {
        MiddlewareCreateRequestDTO r = req(1);
        r.setKibana(true);

        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(r);

        assertThat(out).extracting(c -> c.resource().getKind()).containsExactly("Elasticsearch", "Kibana");
        GenericKubernetesResource kibana = out.get(1).resource();
        assertThat(kibana.getApiVersion()).isEqualTo("kibana.k8s.elastic.co/v1");
        // 与 ES 同名：删除/状态都按实例名逐个 context 找，不需要额外映射
        assertThat(kibana.getMetadata().getName()).isEqualTo("mw-es-abc12345");
        assertThat(spec(kibana)).containsEntry("count", 1);
        @SuppressWarnings("unchecked")
        Map<String, Object> ref = (Map<String, Object>) spec(kibana).get("elasticsearchRef");
        assertThat(ref).containsEntry("name", "mw-es-abc12345");
        assertThat(spec(kibana)).containsEntry("version", "9.5.0");
        // 命名空间有 limits 配额时，Kibana 容器没资源字段会被 quota 拒（真集群验证：一直 Pending）
        @SuppressWarnings("unchecked")
        Map<String, Object> podSpec = (Map<String, Object>) spec(kibana).get("podTemplate");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> containers =
                (List<Map<String, Object>>) ((Map<String, Object>) podSpec.get("spec")).get("containers");
        assertThat((Map<String, Object>) containers.get(0).get("resources")).containsKeys("requests", "limits");
    }

    @Test
    void kibanaIsOffByDefaultAndScaleLeavesItAlone() {
        assertThat(adapter.buildCreate(req(1))).hasSize(1);

        GenericKubernetesResource live = adapter.buildCreate(req(3)).get(0).resource();
        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setMode("CLUSTER");
        scale.setReplicas(5);
        // 即便直接传入 Kibana，也不能把 ES 的扩容参数写进去。
        adapter.applyScale(live, ElasticsearchMiddlewareAdapter.KIBANA, scale);
        assertThat(nodeSet(live)).containsEntry("count", 3);
    }

    @Test
    void kibanaIsAnOptionalAccessoryOfElasticsearch() {
        assertThat(adapter.contexts()).extracting(c -> c.getKind()).containsExactly("Elasticsearch");
        assertThat(adapter.accessoryContexts()).extracting(c -> c.getKind()).containsExactly("Kibana");
    }

    @Test
    void kibanaProblemIsNullWhenGreenOrAbsent() {
        assertThat(ElasticsearchMiddlewareAdapter.kibanaProblem(null)).isNull();

        GenericKubernetesResource kibana = new GenericKubernetesResource();
        kibana.setAdditionalProperty("status", Map.of("health", "green"));
        assertThat(ElasticsearchMiddlewareAdapter.kibanaProblem(kibana)).isNull();
    }

    @Test
    void kibanaProblemSurfacesConditionMessage() {
        // ES 全绿但 Kibana 起不来时，实例状态要降级并说清原因
        GenericKubernetesResource kibana = new GenericKubernetesResource();
        kibana.setAdditionalProperty("status", Map.of(
                "health", "red",
                "conditions", List.of(Map.of(
                        "type", "Ready", "status", "False",
                        "message", "Cannot connect to Elasticsearch"))));

        assertThat(ElasticsearchMiddlewareAdapter.kibanaProblem(kibana))
                .contains("Kibana 异常").contains("Cannot connect to Elasticsearch");
    }

    @Test
    void kibanaProblemFallsBackToHealthWhenNoMessage() {
        GenericKubernetesResource kibana = new GenericKubernetesResource();
        kibana.setAdditionalProperty("status", Map.of("health", "yellow"));

        assertThat(ElasticsearchMiddlewareAdapter.kibanaProblem(kibana)).contains("yellow");
    }

    @Test
    void tlsIsOnByDefault() {
        GenericKubernetesResource res = adapter.buildCreate(req(1)).get(0).resource();

        assertThat(spec(res)).doesNotContainKey("http");
    }

    @Test
    void tlsCanBeDisabledForBothElasticsearchAndKibana() {
        MiddlewareCreateRequestDTO r = req(1);
        r.setTls(false);
        r.setKibana(true);

        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(r);

        @SuppressWarnings("unchecked")
        Map<String, Object> esHttp = (Map<String, Object>) spec(out.get(0).resource()).get("http");
        assertThat(esHttp.toString()).contains("selfSignedCertificate").contains("disabled=true");
        @SuppressWarnings("unchecked")
        Map<String, Object> kbHttp = (Map<String, Object>) spec(out.get(1).resource()).get("http");
        assertThat(kbHttp.toString()).contains("selfSignedCertificate").contains("disabled=true");
    }

    @Test
    void ikInstallsViaInitContainerIntoASharedPluginsVolume() {
        MiddlewareCreateRequestDTO r = req(1);
        r.setIk(true);

        GenericKubernetesResource res = adapter.buildCreate(r).get(0).resource();
        @SuppressWarnings("unchecked")
        Map<String, Object> podSpec = (Map<String, Object>) ((Map<String, Object>) ((List<?>) spec(res).get("nodeSets")).get(0)
                instanceof Map<?, ?> ns ? ((Map<String, Object>) ns).get("podTemplate") : null);
        @SuppressWarnings("unchecked")
        Map<String, Object> pod = (Map<String, Object>) podSpec.get("spec");

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        assertThat(inits).hasSize(1);
        assertThat(inits.get(0)).containsEntry("name", "install-ik");
        assertThat(inits.get(0).get("image")).isEqualTo("docker.elastic.co/elasticsearch/elasticsearch:9.5.0");
        // 分词器从平台对象存储的弹性插件桶取（匿名可读），不再直连第三方站点
        assertThat((String) inits.get(0).get("command").toString())
                .contains("t-25c6a969-elastic-plugins/analysis-ik/9.5.0.zip");
        assertThat(inits.get(0).get("resources")).isNotNull();   // 配额要求 init 容器也有资源
        assertThat((List<?>) pod.get("volumes")).hasSize(1);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> containers = (List<Map<String, Object>>) pod.get("containers");
        assertThat(containers.get(0).get("volumeMounts")).isNotNull();
    }

    @Test
    void ikDownloadPrefixIsConfigurable() {
        adapter.ikDownloadPrefixOverride = "https://mirror.internal/ik";   // 不带结尾斜杠
        MiddlewareCreateRequestDTO r = req(1);
        r.setIk(true);

        @SuppressWarnings("unchecked")
        Map<String, Object> spec = (Map<String, Object>) adapter.buildCreate(r).get(0).resource()
                .getAdditionalProperties().get("spec");
        @SuppressWarnings("unchecked")
        Map<String, Object> ns = (Map<String, Object>) ((List<?>) spec.get("nodeSets")).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> podSpec = (Map<String, Object>) ((Map<String, Object>) ns.get("podTemplate")).get("spec");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inits = (List<Map<String, Object>>) podSpec.get("initContainers");

        assertThat((String) inits.get(0).get("command").toString())
                .contains("https://mirror.internal/ik/9.5.0.zip");
    }

    @Test
    void ikIsOffByDefault() {
        @SuppressWarnings("unchecked")
        Map<String, Object> nodeSet = (Map<String, Object>) ((List<?>) spec(adapter.buildCreate(req(1)).get(0).resource())
                .get("nodeSets")).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) nodeSet.get("podTemplate")).get("spec");
        assertThat(pod).doesNotContainKey("initContainers");
    }

    @Test
    void editingCanInstallIkOnAnExistingInstanceIdempotently() {
        GenericKubernetesResource live = adapter.buildCreate(req(1)).get(0).resource();   // 创建时没勾 ik

        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setMode("CLUSTER");
        scale.setIk(true);
        adapter.applyScale(live, ElasticsearchMiddlewareAdapter.CRD, scale);

        @SuppressWarnings("unchecked")
        Map<String, Object> nodeSet = (Map<String, Object>) ((List<?>) spec(live).get("nodeSets")).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) nodeSet.get("podTemplate")).get("spec");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> inits = (List<Map<String, Object>>) pod.get("initContainers");
        assertThat(inits).hasSize(1);
        assertThat(inits.get(0)).containsEntry("name", "install-ik");
        // 资源没带时不能被抹掉
        @SuppressWarnings("unchecked")
        Map<String, Object> resources =
                (Map<String, Object>) ((List<Map<String, Object>>) pod.get("containers")).get(0).get("resources");
        assertThat(resources).containsKeys("requests", "limits");

        // 再提交一次（编辑弹窗重复保存）不会加第二个 initContainer
        adapter.applyScale(live, ElasticsearchMiddlewareAdapter.CRD, scale);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> again = (List<Map<String, Object>>) pod.get("initContainers");
        assertThat(again).hasSize(1);
    }

    @Test
    void reportsIkStateFromTheLiveCr() {
        // 详情页「已安装」按 CR 现读：台账 spec_json 只有编辑补装时才回写，
        // 创建时就勾了 IK 的老实例库里没有标记 —— 只看 DB 会把已安装显示成未安装
        MiddlewareCreateRequestDTO withIk = req(1);
        withIk.setIk(true);
        assertThat(adapter.ikInstalled(adapter.buildCreate(withIk).get(0).resource())).isTrue();
        assertThat(adapter.ikInstalled(adapter.buildCreate(req(1)).get(0).resource())).isFalse();
        // CR 没读到（集群不可用）时不知道装没装，交给台账的 spec_json 兜底
        assertThat(adapter.ikInstalled(null)).isNull();
    }

    @Test
    void editingWithoutIkFlagLeavesThePodTemplateAlone() {
        GenericKubernetesResource live = adapter.buildCreate(req(1)).get(0).resource();
        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setMode("CLUSTER");
        scale.setReplicas(3);

        adapter.applyScale(live, ElasticsearchMiddlewareAdapter.CRD, scale);

        @SuppressWarnings("unchecked")
        Map<String, Object> nodeSet = (Map<String, Object>) ((List<?>) spec(live).get("nodeSets")).get(0);
        @SuppressWarnings("unchecked")
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) nodeSet.get("podTemplate")).get("spec");
        assertThat(pod).doesNotContainKey("initContainers");
    }

    @Test
    void selectorsUseEckLabels() {
        assertThat(adapter.statusSelector("mw-es-x", "Elasticsearch"))
                .isEqualTo("elasticsearch.k8s.elastic.co/cluster-name=mw-es-x");
        assertThat(adapter.pvcSelector("mw-es-x", "mwi_1"))
                .isEqualTo("elasticsearch.k8s.elastic.co/cluster-name=mw-es-x");
    }

    // ---------------- 业务指标（ES 9 没有抓取端点 → exporter 边车） ----------------

    @Test
    @SuppressWarnings("unchecked")
    void metricsExporterSidecarIsOptInAndReadsCredentialsFromSecret() {
        // 默认关：只有 ES 容器
        assertThat(containers(adapter.buildCreate(req(1)).get(0).resource())).hasSize(1);

        MiddlewareCreateRequestDTO r = req(1);
        r.setMetricsEnabled(true);
        List<Map<String, Object>> cs = containers(adapter.buildCreate(r).get(0).resource());

        assertThat(cs).hasSize(2);
        Map<String, Object> exporter = cs.get(1);
        assertThat(exporter).containsEntry("name", "elasticsearch-exporter");
        // 凭据取 ECK 生成的 Secret（实测它比 Pod 早创建，sidecar 的 secretKeyRef 安全）
        List<Map<String, Object>> env = (List<Map<String, Object>>) exporter.get("env");
        assertThat(env).anySatisfy(e -> {
            assertThat(e).containsEntry("name", "ES_PASSWORD");
            assertThat((Map<String, Object>) e.get("valueFrom")).containsKey("secretKeyRef");
        });
        // 默认开 HTTPS：地址与 TLS 跳过校验必须走命令行参数（该镜像不认 ES_URI/ES_SKIP_TLS_VERIFY——实测）
        List<String> args = (List<String>) exporter.get("args");
        assertThat(args).contains("--es.uri=https://localhost:9200", "--es.ssl-skip-verify");
        // ECK 在 Pod 级设了 runAsNonRoot，镜像用户是 nobody（非数字）→ 必须给数字 uid
        assertThat((Map<String, Object>) exporter.get("securityContext"))
                .containsEntry("runAsUser", 65534);
    }

    @Test
    void metricsSpecTargetsTheExporterPort() {
        MiddlewareAdapter.MetricsSpec spec = adapter.metricsSpec("mw-es-x", "Elasticsearch", "mwi_1");

        assertThat(spec.port()).isEqualTo(9114);
        assertThat(spec.podSelector()).isEqualTo("elasticsearch.k8s.elastic.co/cluster-name=mw-es-x");
    }

    @SuppressWarnings("unchecked")
    private List<Map<String, Object>> containers(GenericKubernetesResource res) {
        Map<String, Object> pod =
                (Map<String, Object>) ((Map<String, Object>) nodeSet(res).get("podTemplate")).get("spec");
        return (List<Map<String, Object>>) pod.get("containers");
    }

    @Test
    @SuppressWarnings("unchecked")
    void ensureMetricsAddsExporterSidecarIdempotently() {
        GenericKubernetesResource live = adapter.buildCreate(req(1)).get(0).resource();   // 创建时没开指标
        MiddlewareScaleRequestDTO scaleReq = new MiddlewareScaleRequestDTO();
        scaleReq.setName("mw-es-abc12345");

        assertThat(adapter.ensureMetrics(live, ElasticsearchMiddlewareAdapter.CRD, scaleReq)).isTrue();
        List<Map<String, Object>> cs = containers(live);
        assertThat(cs).hasSize(2);
        assertThat(cs.get(1)).containsEntry("name", "elasticsearch-exporter");
        assertThat((Map<String, Object>) cs.get(1).get("securityContext")).containsEntry("runAsUser", 65534);
        // 已存在 → 无改动
        assertThat(adapter.ensureMetrics(live, ElasticsearchMiddlewareAdapter.CRD, scaleReq)).isFalse();
    }

    // ==================== 编辑时开/关 Kibana ====================
    // applyAccessory 的集群 IO 很薄（读 → 删/建）；决定「补建成什么样」的是下面这些纯函数，
    // 断言的正是「补出来的 CR 与创建时同款」。

    @Test
    @SuppressWarnings("unchecked")
    void kibanaSpecKeepsVersionTlsAndResourcesForRecreate() {
        Map<String, Object> spec = ElasticsearchMiddlewareAdapter.kibanaSpec("mw-es-abc12345", "9.6.1", true,
                "harbor.example/docker.elastic.co/kibana/kibana:9.6.1");
        assertThat(spec).containsEntry("image", "harbor.example/docker.elastic.co/kibana/kibana:9.6.1");

        assertThat(spec).containsEntry("version", "9.6.1").containsEntry("count", 1);
        assertThat((Map<String, Object>) spec.get("elasticsearchRef"))
                .containsEntry("name", "mw-es-abc12345");
        assertThat(spec).doesNotContainKey("http");   // 开 TLS 时不写 http（ECK 默认自签）
        Map<String, Object> pod = (Map<String, Object>) ((Map<String, Object>) spec.get("podTemplate")).get("spec");
        List<Map<String, Object>> cs = (List<Map<String, Object>>) pod.get("containers");
        assertThat(cs).hasSize(1);
        assertThat(cs.get(0)).containsEntry("name", "kibana");
        // 命名空间有 limits 配额时缺资源会被拒（真集群验证过），补建同样要带
        assertThat((Map<String, Object>) cs.get(0).get("resources"))
                .isEqualTo(ElasticsearchMiddlewareAdapter.KIBANA_RESOURCES);
    }

    @Test
    @SuppressWarnings("unchecked")
    void kibanaSpecFollowsEsHttpWhenTlsDisabled() {
        Map<String, Object> spec = ElasticsearchMiddlewareAdapter.kibanaSpec("mw-es-x", "9.5.0", false,
                "docker.elastic.co/kibana/kibana:9.5.0");
        assertThat(spec).doesNotContainKey("image");

        assertThat((Map<String, Object>) ((Map<String, Object>) spec.get("http")).get("tls"))
                .containsKey("selfSignedCertificate");
    }

    @Test
    void esVersionComesFromLiveCrWithAFallback() {
        assertThat(ElasticsearchMiddlewareAdapter.esVersion(adapter.buildCreate(req(1)).get(0).resource()))
                .isEqualTo("9.5.0");

        MiddlewareCreateRequestDTO v = req(1);
        v.setVersion("9.4.2");
        assertThat(ElasticsearchMiddlewareAdapter.esVersion(adapter.buildCreate(v).get(0).resource()))
                .isEqualTo("9.4.2");

        // CR 里没写 version（被手工改过/剥离）→ 平台默认
        GenericKubernetesResource bare = new GenericKubernetesResource();
        bare.setAdditionalProperty("spec", Map.of());
        assertThat(ElasticsearchMiddlewareAdapter.esVersion(bare)).isEqualTo("9.5.0");
    }

    @Test
    void applyAccessoryIgnoresNullExpectation() {
        // null = 不处理：既不读也不写集群（其它中间件 / 老前端都走这条），因此 client 可以是 null
        assertThat(adapter.applyAccessory(null, new MiddlewareScaleRequestDTO())).isFalse();
    }

    @Test
    void dataProblemStaysSilentUnlessClusterHealthIsRed() {
        // 状态刷新会反复调它：green / yellow / 拿不到 health 时**不许碰网络**，
        // 所以这里故意传 null client —— 真发请求就会 NPE，测试立刻红
        for (String health : new String[]{"green", "yellow", "unknown", null}) {
            assertThat(adapter.dataProblem(null, "demo", "mw-es-x", liveWithHealth(health))).isNull();
        }
        // CR 上根本没有 status（刚创建）也不问
        assertThat(adapter.dataProblem(null, "demo", "mw-es-x", new GenericKubernetesResource())).isNull();
    }

    /** 诊断读取凭据失败时仍保留 red，不把凭据请求原文拼入实例状态。 */
    @Test
    void redStatusSurvivesSecretReadFailureWithoutLeakingDiagnostics() {
        KubernetesClient client = mock(KubernetesClient.class);
        when(client.secrets()).thenThrow(new KubernetesClientException("https://internal/secret-marker", 403, null));
        assertThat(adapter.dataProblem(client, "demo", "mw-es-x", liveWithHealth("red")))
                .contains("red", "分片", "403").doesNotContain("secret-marker", "internal");
    }

    private static GenericKubernetesResource liveWithHealth(String health) {
        GenericKubernetesResource res = new GenericKubernetesResource();
        res.setAdditionalProperty("status", health == null ? Map.of() : Map.of("health", health));
        return res;
    }

    /** 规格合法但缺少容器模板时，副本数仍先更新，不能补造主容器。 */
    @Test
    void scaleRetainsCountUpdateWhenTemplateIsIncomplete() {
        GenericKubernetesResource live = adapter.buildCreate(req(1)).get(0).resource();
        Map<String, Object> first = nodeSet(live);
        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setReplicas(3);
        scale.setIk(true);
        for (Object template : List.of("unexpected", Map.of(), Map.of("spec", Map.of("containers", List.of())))) {
            first.put("count", 1);
            first.put("podTemplate", template);
            adapter.applyScale(live, ElasticsearchMiddlewareAdapter.CRD, scale);
            assertThat(first).containsEntry("count", 3).containsEntry("podTemplate", template);
        }
    }

    /** 非绿色 Kibana 优先使用第一条有消息的失败条件。 */
    @Test
    void kibanaKeepsFirstNonBlankFailureInConditionOrder() {
        GenericKubernetesResource kb = new GenericKubernetesResource();
        kb.setAdditionalProperty("status", Map.of("health", "red", "conditions", List.of(
                "unexpected", Map.of("status", "False", "message", " "),
                Map.of("status", "True", "message", "ok"),
                Map.of("status", "False", "message", "first"),
                Map.of("status", "False", "message", "second"))));
        assertThat(ElasticsearchMiddlewareAdapter.kibanaProblem(kb)).isEqualTo("Kibana 异常：first");
    }

}
