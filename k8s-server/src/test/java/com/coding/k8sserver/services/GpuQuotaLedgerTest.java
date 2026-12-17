package com.coding.k8sserver.services;

import com.coding.data.mapper.k8s.GpuQuotaMapper;
import com.coding.data.mapper.k8s.GpuQuotaPolicyMapper;
import com.coding.k8sserver.services.GpuQuotaLedger.Rule;
import com.coding.k8sserver.services.GpuQuotaPodInventory.LivePod;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.GpuQuotaRules;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class GpuQuotaLedgerTest {
    private final GpuQuotaPodInventory inventory = mock();
    private final Map<String,LivePod> live = new ConcurrentHashMap<>();
    private GpuQuotaMapper mapper;
    private GpuQuotaPolicyMapper policies;
    private TransactionTemplate tx;
    private JdbcTemplate sql;
    private GpuQuotaLedger first;

    @BeforeEach void setup() throws Exception {
        var db = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        sql = new JdbcTemplate(db);
        String ddl = Files.readString(Path.of("../platform-data/src/main/resources/db/migration/V2026_12_10_7__gpu_quota.sql"));
        for (var statement : ddl.split(";")) {
            if (!statement.isBlank()) sql.execute(statement.replace(" ENGINE=InnoDB DEFAULT CHARSET=utf8mb4",""));
        }
        String policy = Files.readString(Path.of("../platform-data/src/main/resources/db/migration/V2026_12_10_8__gpu_quota_policy.sql"));
        sql.execute(policy.substring(0,policy.indexOf(" ENGINE=InnoDB")));
        var cfg = new Configuration();
        cfg.addMapper(GpuQuotaPolicyMapper.class);
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(GpuQuotaMapper.class);
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(cfg);
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(GpuQuotaMapper.class);
        policies = new SqlSessionTemplate(factory.getObject()).getMapper(GpuQuotaPolicyMapper.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        when(inventory.namespaceUid("c","ns")).thenReturn("ns-1");
        when(inventory.snapshot(eq("c"),eq("ns"),eq("ns-1"),anyMap())).thenAnswer(call -> Map.copyOf(live));
        first = replica(0);
        replace(1,2);
    }

    private GpuQuotaLedger replica(long boundMs) { return new GpuQuotaLedger(mapper,inventory,tx,boundMs); }

    private Rule rule(String id,long limit) {
        return new Rule(id,"nvidia.com/gpu",List.of(Map.of("test/product",id)),limit,"ADMISSION");
    }

    private void replace(long rtx,long a100) {
        first.replace("c","ns","ns-1",List.of(rule("rtx",rtx),rule("a100",a100)));
    }

    private void reserve(GpuQuotaLedger ledger,String request,String podUid,Map<String,Long> amounts,boolean dryRun) {
        ledger.reserve("c","ns","ns-1",request,"same-name",podUid,dryRun,rules -> amounts);
    }

    private long used(String id) {
        return first.list("c","ns","ns-1").stream().filter(v -> v.rule().specId().equals(id)).findFirst().orElseThrow().used();
    }

    @Test void simultaneousReplicasGrantOnlyOneLastCardAndReplayIsIdempotent() throws Exception {
        replace(4,2);
        for (int i = 0; i < 3; i++) {
            String pod = "deployment-" + i;
            first.reserve("c","ns","ns-1","req-" + pod,pod,pod,false,rules -> Map.of("rtx",1L));
            live.put(pod,new LivePod(pod,pod,false,Map.of("rtx",1L)));
        }
        assertThat(first.list("c","ns","ns-1")).anySatisfy(v -> {
            assertThat(v.rule().specId()).isEqualTo("rtx");
            assertThat(v.rule().hard()-v.used()).isEqualTo(1);
        }).anySatisfy(v -> {
            assertThat(v.rule().specId()).isEqualTo("a100");
            assertThat(v.rule().hard()-v.used()).isEqualTo(2);
        });
        var gate = new CyclicBarrier(2);
        try (var pool = Executors.newFixedThreadPool(2)) {
            List<Future<Boolean>> results = new ArrayList<>();
            for (String uid : List.of("a","b")) {
                results.add(pool.submit(() -> {
                    gate.await(5,TimeUnit.SECONDS);
                    try {
                        reserve(replica(0),"req-" + uid,uid,Map.of("rtx",1L),false);
                        return true;
                    } catch (IllegalArgumentException e) {
                        assertThat(e).hasMessageContaining("额度不足");
                        return false;
                    }
                }));
            }
            boolean a = results.get(0).get(10,TimeUnit.SECONDS);
            assertThat(results.get(1).get(10,TimeUnit.SECONDS)).isNotEqualTo(a);
            String winner = a ? "a" : "b";
            reserve(replica(0),"req-" + winner,winner,Map.of("rtx",1L),false);
        }
        assertThat(used("rtx")).isEqualTo(4);
        assertThat(used("a100")).isZero();
        live.put("deployment-0",new LivePod("deployment-0","deployment-0",true,Map.of()));
        assertThat(used("rtx")).isEqualTo(3);
        reserve(first,"replacement","replacement",Map.of("rtx",1L),false);
    }

    @Test void dryRunAndMultiSpecFailuresHaveNoPartialWrites() {
        reserve(first,"req1","pod1",Map.of("rtx",1L,"a100",2L),true);
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM platform_gpu_pod_claim",Integer.class)).isZero();
        assertThatThrownBy(() -> reserve(first,"req2","pod2",Map.of("a100",1L,"rtx",2L),false)).hasMessageContaining("额度不足");
        assertThat(used("a100")).isZero();
        reserve(first,"req3","pod3",Map.of("rtx",1L,"a100",2L),false);
        assertThatThrownBy(() -> replace(5,1)).hasMessageContaining("低于现有用量");
        assertThat(first.rules("c","ns","ns-1")).extracting(Rule::hard).containsExactly(1L,2L);
        assertThatThrownBy(() -> reserve(first,"req3","other-uid",Map.of("rtx",1L),false)).hasMessageContaining("不同的 Pod UID");
    }

    @Test void freezeAndRevokeDenyNewAllocationsWhileExistingPodsDrain() {
        reserve(first,"req1","pod1",Map.of("rtx",1L),false);
        replace(0,2);
        assertThat(used("rtx")).isEqualTo(1);
        assertThatThrownBy(() -> reserve(first,"req2","pod2",Map.of("rtx",1L),false)).hasMessageContaining("额度不足");
        first.replace("c","ns","ns-1",List.of(rule("a100",2)));
        assertThat(first.rules("c","ns","ns-1")).extracting(Rule::specId).containsExactly("a100");
        assertThat(used("rtx")).isEqualTo(1);
        reserve(first,"req3","pod3",Map.of("a100",1L),false);
        assertThatThrownBy(() -> reserve(first,"req2","pod2",Map.of("rtx",1L),false)).hasMessageContaining("未获批");
        live.put("pod1",new LivePod("pod1","same-name",true,Map.of()));
        assertThat(first.list("c","ns","ns-1")).extracting(v -> v.rule().specId()).containsExactly("a100");
    }

    @Test void uidLinksAndReleasesTerminalOrDeletedPodsAcrossRestarts() {
        reserve(first,"request-old","uid-old",Map.of("rtx",1L),false);
        live.put("uid-old",new LivePod("uid-old","same-name",false,Map.of("rtx",1L)));
        replica(0).reconcile("c","ns","ns-1");
        assertThat(used("rtx")).isEqualTo(1);
        assertThatThrownBy(() -> reserve(first,"request-next","uid-next",Map.of("rtx",1L),false)).hasMessageContaining("额度不足");
        live.put("uid-old",new LivePod("uid-old","same-name",true,Map.of()));
        reserve(replica(0),"request-next","uid-next",Map.of("rtx",1L),false);
        assertThat(used("rtx")).isEqualTo(1);
        live.clear();
        // The terminal old Pod's name cannot release the new, still-unobserved Pod.
        assertThat(used("rtx")).isEqualTo(1);
        live.put("uid-next",new LivePod("uid-next","same-name",false,Map.of("rtx",1L)));
        replica(0).reconcile("c","ns","ns-1");
        live.clear();
        assertThat(used("rtx")).isZero();
    }

    @Test void absentPodRequiresProvenWriteHorizonAndFreshSuccessfulList() {
        reserve(first,"r","uid",Map.of("rtx",1L),false);
        var bounded = replica(60_000);
        bounded.reconcile("c","ns","ns-1");
        assertThat(used("rtx")).isEqualTo(1);
        sql.update("UPDATE platform_gpu_pod_claim SET reserved_at = DATEADD('MINUTE',-5,CURRENT_TIMESTAMP)");
        first.reconcile("c","ns","ns-1");
        assertThat(used("rtx")).isEqualTo(1);
        when(inventory.snapshot(eq("c"),eq("ns"),eq("ns-1"),anyMap())).thenThrow(new IllegalStateException("list forbidden"));
        assertThatThrownBy(() -> bounded.reconcile("c","ns","ns-1")).hasMessageContaining("forbidden");
        assertThatThrownBy(() -> reserve(first,"another","another",Map.of("a100",1L),false)).hasMessageContaining("forbidden");
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM platform_gpu_pod_claim",Integer.class)).isEqualTo(1);
        doReturn(Map.of()).when(inventory).snapshot(eq("c"),eq("ns"),eq("ns-1"),anyMap());
        bounded.reconcile("c","ns","ns-1");
        assertThat(used("rtx")).isZero();
    }

    @Test void enrollmentAccountsForExistingPodsAndDoesNotTransferNamespaceIdentity() {
        sql.update("DELETE FROM platform_gpu_quota_scope");
        live.put("preexisting",new LivePod("preexisting","deployment-abcd",false,Map.of("rtx",1L)));
        assertThatThrownBy(() -> replace(0,3)).hasMessageContaining("低于现有用量");
        replace(1,2);
        assertThat(used("rtx")).isEqualTo(1);
        assertThatThrownBy(() -> reserve(first,"r","p",Map.of("rtx",1L),false)).hasMessageContaining("额度不足");
        when(inventory.namespaceUid("c","ns")).thenReturn("ns-2");
        assertThat(first.rules("c","ns","ns-2")).isEmpty();
        assertThatThrownBy(() -> first.reserve("c","ns","ns-2","r2","same-name","p2",false,r -> Map.of("rtx",1L)))
                .hasMessageContaining("尚未配置");
        replica(0).reconcile("c","ns","ns-1");
        assertThat(mapper.scopes()).isEmpty();
        assertThat(sql.queryForObject("SELECT COUNT(*) FROM platform_gpu_pod_claim",Integer.class)).isZero();
    }

    @Test void failedClaimWriteCannotReturnAnAllowDecision() {
        sql.execute("ALTER TABLE platform_gpu_pod_claim ADD CONSTRAINT reject_test_uid CHECK(pod_uid <> 'write-fails')");
        assertThatThrownBy(() -> reserve(first,"r","write-fails",Map.of("rtx",1L),false)).isInstanceOf(RuntimeException.class);
        assertThat(used("rtx")).isZero();
        reserve(replica(0),"retry","ok",Map.of("rtx",1L),false);
        assertThat(used("rtx")).isEqualTo(1);
    }

    @Test void onlyCurrentUidAndRevisionCanAcknowledgeOrRetryPolicy() {
        policies.ensure("c","ns","ns-1");
        policies.ensure("c","ns","another-uid");
        assertThat(policies.find("c","ns").getRevision()).isZero();
        assertThat(policies.start("c","ns","ns-1",0,"[1]")).isEqualTo(1);
        assertThat(policies.start("c","ns","ns-1",0,"[3]")).isZero();
        assertThat(policies.start("c","ns","ns-1",1,"[2]")).isEqualTo(1);
        assertThat(policies.finish("c","ns","ns-1",1,"READY","stale")).isZero();
        assertThat(policies.managed()).singleElement().satisfies(p -> {
            assertThat(p.getDesiredJson()).isEqualTo("[2]");
            assertThat(p.getRevision()).isEqualTo(2L);
        });
        assertThat(policies.reset("c","ns","ns-1","ns-2")).isEqualTo(1);
        assertThat(policies.start("c","ns","ns-2",0,"[]")).isEqualTo(1);
        assertThat(policies.finish("c","ns","ns-1",1,"READY","old namespace")).isZero();
        assertThat(policies.finish("c","ns","ns-2",1,"READY","ok")).isEqualTo(1);
        assertThat(policies.managed()).singleElement().satisfies(p -> assertThat(p.getStatus()).isEqualTo("READY"));
    }

    @Test void podListMustBeCompleteAndTerminatingStillCountsUntilTerminal() {
        var clients = mock(KubernetesClientFactory.class);
        var client = mock(KubernetesClient.class,RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("c")).thenReturn(client);
        var ns = new NamespaceBuilder().withNewMetadata().withName("ns").withUid("ns-1").endMetadata().build();
        io.fabric8.kubernetes.client.dsl.Resource<Namespace> nsResource = mock();
        when(client.namespaces().withName("ns")).thenReturn(nsResource);
        when(nsResource.get()).thenReturn(ns);
        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<Pod,PodList,io.fabric8.kubernetes.client.dsl.PodResource> pods = mock();
        when(client.pods().inNamespace("ns")).thenReturn(pods);
        var scanner = new GpuQuotaPodInventory(clients);
        var metadata = new ListMetaBuilder().withResourceVersion("101").build();
        when(pods.list()).thenReturn(new PodListBuilder().withMetadata(metadata).build());
        assertThat(scanner.snapshot("c","ns","ns-1")).isEmpty();
        metadata.setContinue("next-page");
        when(pods.list()).thenReturn(new PodListBuilder().withMetadata(metadata).build());
        assertThatThrownBy(() -> scanner.snapshot("c","ns","ns-1")).hasMessageContaining("不完整");
        metadata.setContinue(null);

        var deleting = new PodBuilder().withNewMetadata().withNamespace("ns").withName("controller-pod").withUid("actual")
                .withDeletionTimestamp("2026-12-10T00:00:00Z").endMetadata().withNewStatus().withPhase("Running").endStatus().build();
        var finished = new PodBuilder(deleting).editMetadata().withUid("finished").endMetadata()
                .editStatus().withPhase("Succeeded").endStatus().build();
        when(pods.list()).thenReturn(new PodListBuilder().withMetadata(metadata).withItems(deleting,finished).build());
        var classifier = mock(GpuQuotaRules.class);
        try (var rules = mockStatic(GpuQuotaRules.class)) {
            rules.when(() -> GpuQuotaRules.observe(client)).thenReturn(classifier);
            when(classifier.classifyExisting(deleting)).thenReturn(Map.of("rtx",1L));
            var snapshot = scanner.snapshot("c","ns","ns-1");
            assertThat(snapshot.get("actual").amounts()).containsEntry("rtx",1L);
            assertThat(snapshot.get("actual").terminal()).isFalse();
            assertThat(snapshot.get("finished").terminal()).isTrue();
            verify(classifier,never()).classifyExisting(finished);
        }
    }

    @Test void namespaceRecreationWaitsForUnobservedWritesToSettle() {
        reserve(first,"old-request","late-uid",Map.of("rtx",1L),false);
        when(inventory.namespaceUid("c","ns")).thenReturn(null);
        first.reconcile("c","ns","ns-1");
        assertThat(mapper.scopes()).hasSize(1);
        when(inventory.namespaceUid("c","ns")).thenReturn("ns-2");
        when(inventory.snapshot("c","ns","ns-2")).thenAnswer(call -> Map.copyOf(live));
        when(inventory.snapshot(eq("c"),eq("ns"),eq("ns-2"),anyMap())).thenAnswer(call -> Map.copyOf(live));
        assertThatThrownBy(() -> first.replace("c","ns","ns-2",List.of(rule("rtx",1)))).hasMessageContaining("未确认完成");
        live.put("late-uid",new LivePod("late-uid","same-name",false,Map.of("rtx",1L)));
        first.replace("c","ns","ns-2",List.of(rule("rtx",1)));
        assertThat(first.list("c","ns","ns-2").getFirst().used()).isEqualTo(1);
    }

    @Test void recordedPodSurvivesHardwareRemovalWithoutTrustingNewOrChangedPods() {
        reserve(first,"req","old-uid",Map.of("rtx",1L),false);
        var clients = mock(KubernetesClientFactory.class);
        var client = mock(KubernetesClient.class,RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("c")).thenReturn(client);
        var ns = new NamespaceBuilder().withNewMetadata().withName("ns").withUid("ns-1").endMetadata().build();
        io.fabric8.kubernetes.client.dsl.Resource<Namespace> resource = mock();
        when(client.namespaces().withName("ns")).thenReturn(resource);
        when(resource.get()).thenReturn(ns);
        when(client.nodes().list()).thenReturn(new NodeListBuilder().build());
        io.fabric8.kubernetes.client.dsl.NonNamespaceOperation<Pod,PodList,io.fabric8.kubernetes.client.dsl.PodResource> pods = mock();
        when(client.pods().inNamespace("ns")).thenReturn(pods);
        var job = new PodBuilder().withNewMetadata().withNamespace("ns").withName("same-name").withUid("old-uid")
                .addToLabels(GpuQuotaRules.SPEC_LABEL,"rtx").endMetadata()
                .withNewSpec().withNodeName("removed").addNewContainer().withName("train").withNewResources()
                .addToLimits("nvidia.com/gpu",new Quantity("1")).endResources().endContainer().endSpec().build();
        var page = new PodListBuilder().withNewMetadata().withResourceVersion("123").endMetadata().withItems(job).build();
        when(pods.list()).thenReturn(page);
        var ledger = new GpuQuotaLedger(mapper,new GpuQuotaPodInventory(clients),tx,0);
        assertThat(ledger.list("c","ns","ns-1")).anyMatch(v -> "rtx".equals(v.rule().specId()) && v.used()==1);
        reserve(ledger,"another","other-uid",Map.of("a100",1L),true);
        assertThatThrownBy(() -> reserve(ledger,"too-many","excess-uid",Map.of("a100",3L),true))
                .hasMessageContaining("额度不足").hasMessageContaining("上限 2 张");
        page.getItems().getFirst().getSpec().getContainers().getFirst().getResources().getLimits().put("nvidia.com/gpu",new Quantity("2"));
        assertThatThrownBy(() -> ledger.list("c","ns","ns-1")).hasMessageContaining("预占");
        var existing = page.getItems().getFirst();
        existing.getSpec().getContainers().getFirst().getResources().getLimits().put("nvidia.com/gpu",new Quantity("1"));
        existing.getMetadata().getLabels().put(GpuQuotaRules.SPEC_LABEL,"a100");
        assertThatThrownBy(() -> ledger.list("c","ns","ns-1")).hasMessageContaining("预占");
        existing.getMetadata().getLabels().put(GpuQuotaRules.SPEC_LABEL,"rtx");
        existing.getMetadata().setUid("unknown-uid");
        assertThatThrownBy(() -> ledger.list("c","ns","ns-1")).hasMessageContaining("无法核对存量");
    }
}
