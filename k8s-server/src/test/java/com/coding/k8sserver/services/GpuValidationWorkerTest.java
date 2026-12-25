package com.coding.k8sserver.services;

import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.gpu.GpuValidationGroups.Group;
import com.coding.data.mapper.k8s.GpuValidationMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.DraInventory;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证 GPU 验收记录与集群任务之间的状态推进。 */
class GpuValidationWorkerTest {
    final KubernetesClient client = mock();
    final KubernetesClientFactory clients = mock();
    final GpuValidationJobs jobs = mock();
    final GpuValidationInventory inventory = mock();
    GpuValidationMapper mapper;
    TransactionTemplate tx;
    GpuValidationWorker worker;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach void setup() throws Exception {
        DriverManagerDataSource db =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1","sa","");
        JdbcTemplate sql = new JdbcTemplate(db);
        sql.execute("CREATE TABLE k8s_cluster(cluster_id varchar(64) primary key, enabled boolean, deleted_at timestamp)");
        sql.update("INSERT INTO k8s_cluster VALUES('c',true,null)");
        String migration = Files.readString(Path.of("../platform-data/src/main/resources/db/migration/V2026_12_10_6__gpu_validation.sql"));
        sql.execute(migration.substring(0, migration.indexOf(" ENGINE=InnoDB")));
        Configuration cfg = new Configuration();
        cfg.setMapUnderscoreToCamelCase(true);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(db);
        factory.setConfiguration(cfg);
        factory.setMapperLocations(new ClassPathResource("mapper/k8s/GpuValidationMapper.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(GpuValidationMapper.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(db));
        when(clients.getAdminClient("c")).thenReturn(client);
        worker = replica();
    }

    private GpuValidationWorker replica() { return new GpuValidationWorker(mapper,clients,inventory,jobs,tx); }

    private Group group(String key, String selected) {
        return new Group(key,"pool","rtx-4090-24gb","GeForce-RTX-4090","amd64","deviceclass.resource.kubernetes.io/rtx-4090-24gb",
                "NOT_LISTED",null,List.of("node-a"),selected,Map.of("product","rtx"),Map.of("nominalGb","24","driverVersion","590.12"),"POOL",null);
    }

    private Result result(String status, String uid) {
        Result r = new Result();
        r.setStatus(status);
        r.setJobUid(uid);
        return r;
    }

    @Test void noCardsAndNoFreeCardsDoNotLaunchOrReportSuccess() {
        when(inventory.current("c",client)).thenReturn(List.of());
        worker.tick();
        assertThat(worker.list("c",null)).isEmpty();
        when(inventory.current("c",client)).thenReturn(List.of(group("g",null)));
        worker.tick();
        worker.tick();
        GpuValidationView view = worker.list("c",null).getFirst();
        assertThat(view.getOfficialStatus()).isEqualTo("UNLISTED");
        assertThat(view.getStatus()).isEqualTo("WAITING");
        assertThat(view.getAttempt()).isEqualTo(1);
        assertThat(mapper.history("c","g")).hasSize(1);
        verifyNoInteractions(jobs);
    }

    @Test void twoWorkersRetestingOneGroupPersistOnlyOneAttempt() throws Exception {
        when(inventory.current("c",client)).thenReturn(List.of(group("g","node-a")));
        try (ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-GpuValidationWorkerTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<GpuValidationView> first = workers.submit(() -> worker.retest("c","g"));
            Future<GpuValidationView> second = workers.submit(() -> replica().retest("c","g"));
            assertThat(first.get().getId()).isEqualTo(second.get().getId());
        }
        assertThat(mapper.history("c","g")).hasSize(1);
        verifyNoInteractions(jobs);
    }

    @Test void restartResumesSameJobAndArchivesBeforeUidScopedCleanup() {
        when(inventory.current("c",client)).thenReturn(List.of(group("g","node-a")));
        Result passed = result("PASSED","uid-a");
        passed.setGpuUuid("GPU-simulated"); passed.setProduct("GeForce RTX 4090");
        passed.setNodeName("node-a"); passed.setComputation("verified checksum");
        passed.setImageDigest("example@sha256:test"); passed.setDriverVersion("590.12"); passed.setLog("archived output");
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null),passed);
        when(jobs.ensure(eq(client),any())).thenReturn(result("PENDING","uid-a"));
        worker.tick();
        String first = mapper.latest("c","g").getId();
        replica().tick();
        assertThat(mapper.latest("c","g").isCleanupPending()).isTrue();
        assertThat(worker.log("c",first)).isEqualTo("archived output");
        assertThat(worker.log("other",first)).isEmpty();
        verify(jobs,never()).cleanup(any(),any());
        when(jobs.cleanup(eq(client),any())).thenAnswer(call -> {
            GpuValidationJobDTO req = call.getArgument(1);
            assertThat(req.getArchived()).isTrue();
            assertThat(req.getJobUid()).isEqualTo("uid-a");
            assertThat(req.getAttemptKey()).isEqualTo(first);
            return result("CLEANED","uid-a");
        });
        replica().tick();
        assertThat(mapper.latest("c","g").isCleanupPending()).isFalse();
        assertThat(worker.list("c",null).getFirst().getStatus()).isEqualTo("PASSED");
        worker.retest("c","g");
        assertThat(worker.list("c","g")).extracting("status").containsExactly("PENDING","PASSED");
        verify(jobs,times(1)).ensure(eq(client),any());
    }

    @Test void recoveryKeepsTheOriginalIdentityWhenAuthorizationTemporarilyFails() {
        when(inventory.current("c",client)).thenReturn(List.of(group("g","node-a")));
        when(jobs.observe(eq(client),any())).thenThrow(new KubernetesClientException("forbidden",403,null))
                .thenReturn(result("ABSENT",null));
        when(jobs.ensure(eq(client),any())).thenReturn(result("PENDING","uid"));
        worker.tick();
        GpuValidationView blocked = worker.list("c",null).getFirst();
        assertThat(blocked.getStatus()).isEqualTo("BLOCKED");
        assertThat(blocked.getMessage()).contains("403");
        replica().tick();
        GpuValidationView resumed = worker.list("c",null).getFirst();
        assertThat(resumed.getStatus()).isEqualTo("RUNNING");
        assertThat(resumed.getId()).isEqualTo(blocked.getId());
        verify(jobs,times(1)).ensure(eq(client),any());
    }

    @Test void admissionDenialWithConfirmedAbsentJobReleasesSlotAndAllowsExplicitRetry() {
        when(inventory.current("c",client)).thenReturn(List.of(group("g","node-a")));
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null));
        when(jobs.ensure(eq(client),any())).thenThrow(new KubernetesClientException("quota",403,null));
        worker.tick();
        assertThat(worker.list("c",null).getFirst().getMessage()).contains("403");
        assertThat(mapper.work("c")).isEmpty();
        assertThat(worker.retest("c","g").getAttempt()).isEqualTo(2);
    }

    @Test void selectionFreezesActualGroupMembershipAfterWaiting() {
        when(inventory.current("c",client)).thenReturn(List.of(group("g",null)));
        worker.tick();
        Group original = group("g","node-a");
        Group expanded = new Group(original.groupKey(),original.pool(),original.specId(),original.product(),original.architecture(),
                original.resourceKey(),original.officialStatus(),original.officialSource(),List.of("node-a","node-b"),"node-b",
                original.selector(),original.baseline(),original.scope(),null);
        when(inventory.current("c",client)).thenReturn(List.of(expanded));
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null));
        when(jobs.ensure(eq(client),any())).thenReturn(result("PENDING","uid"));
        worker.tick();
        GpuValidationView historic = worker.list("c","g").getFirst();
        assertThat(historic.getRepresentative()).isEqualTo("node-b");
        assertThat(historic.getNodes()).containsExactly("node-a","node-b");
    }

    @Test void changedConfigurationCannotInheritLateSuccess() {
        when(inventory.current("c",client)).thenReturn(List.of(group("old","node-a")));
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null),result("PASSED","uid-old"));
        when(jobs.ensure(eq(client),any())).thenReturn(result("PENDING","uid-old"));
        worker.tick();
        when(inventory.current("c",client)).thenReturn(List.of(group("new",null)));
        worker.tick();
        assertThat(worker.list("c",null)).extracting("status").containsExactly("WAITING");
        assertThat(mapper.latest("c","old").getStatus()).isEqualTo("BLOCKED");
    }

    @Test void jobLosingCapacityIsArchivedAndRetriedWithNewIdentityAfterCleanup() {
        when(inventory.current("c",client)).thenReturn(List.of(group("g","node-a")));
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null),result("WAITING_GPU","uid-1"),result("ABSENT",null));
        when(jobs.ensure(eq(client),any())).thenReturn(result("PENDING","uid-1"),result("RUNNING","uid-2"));
        when(jobs.cleanup(eq(client),any())).thenReturn(result("CLEANED","uid-1"));
        worker.tick();
        String old = mapper.latest("c","g").getId();
        worker.tick();
        assertThat(mapper.latest("c","g").getStatus()).isEqualTo("WAITING");
        when(inventory.current("c",client)).thenReturn(List.of(group("g",null)));
        worker.tick();
        assertThat(mapper.latest("c","g").getId()).isEqualTo(old);
        when(inventory.current("c",client)).thenReturn(List.of(group("g","node-a")));
        worker.tick();
        assertThat(mapper.latest("c","g").getId()).isNotEqualTo(old);
        assertThat(mapper.latest("c","g").getRaceRetries()).isEqualTo(1);
    }

    @Test void classConflictBlocksOnlyOneGroup() throws Exception {
        when(inventory.current("c",client)).thenReturn(List.of(group("a","node-a"),group("b","node-a")));
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null));
        when(jobs.ensure(eq(client),any()))
                .thenThrow(new DraInventory.ClassConflict("a"))
                .thenReturn(result("PENDING","uid-b"));
        worker.tick();
        replica().tick();
        assertThat(mapper.latest("c","a").getStatus()).isEqualTo("BLOCKED");
        assertThat(mapper.latest("c","a").getMessage()).contains("DeviceClass");
        assertThat(mapper.latest("c","b").getJobUid()).isEqualTo("uid-b");
        assertThat(mapper.work("c")).hasSize(1);
    }

    @Test void pendingCleanupHoldsSlotOnlyWhileReleaseIsUnconfirmed() {
        when(inventory.current("c",client)).thenReturn(List.of(group("a","node-a"),group("b","node-a")));
        when(jobs.observe(eq(client),any())).thenReturn(result("ABSENT",null));
        when(jobs.ensure(eq(client),any())).thenReturn(result("FAILED","uid-a"),result("RUNNING","uid-b"));
        when(jobs.cleanup(eq(client),any())).thenThrow(new KubernetesClientException("denied",403,null));
        when(jobs.released(eq(client),any())).thenReturn(false,true);
        worker.tick();
        worker.tick();
        assertThat(mapper.latest("c","b").getStatus()).isEqualTo("PENDING");
        worker.tick();
        assertThat(mapper.latest("c","b").getJobUid()).isEqualTo("uid-b");
        assertThat(mapper.latest("c","a").isCleanupPending()).isTrue();
        assertThat(mapper.latest("c","a").getRecoveryMessage()).contains("403");
    }

    @Test void coldReadDoesNotStartAClusterScan() {
        assertThat(worker.recent("c")).isEmpty();
        verify(inventory).recent("c",client);
        verify(inventory,never()).current(anyString(),any());
    }
}
