package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuValidationJobDTO.Result;
import com.coding.common.models.k8s.dto.GpuValidationJobDTO;
import com.coding.common.models.k8s.dto.GpuValidationView;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.coding.common.models.k8s.gpu.GpuValidationGroups.Group;
import com.coding.common.models.k8s.gpu.GpuValidationGroups;
import com.coding.data.mapper.k8s.GpuValidationMapper;
import com.coding.data.models.k8s.GpuValidationRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.DraInventory;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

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
        // 数据库仍以 RUNNING 保留执行槽，列表按探针实际进度显示。
        assertThat(mapper.latest("c", "g").getStatus()).isEqualTo("RUNNING");
        assertThat(resumed.getStatus()).isEqualTo("PENDING");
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

    /** 第一轮模拟只完成 Job 创建，后续使用实际的 observe/released/cleanup 和 Mapper。 */
    private GpuValidationProbe start(KubernetesApiFixture api, GpuValidationJobs live, List<Group> groups) {
        when(clients.getAdminClient("c")).thenReturn(api.client);
        when(inventory.current("c", api.client)).thenReturn(groups);
        List<GpuValidationProbe> created = new ArrayList<>();
        doAnswer(invocation -> {
            GpuValidationJobDTO req = invocation.getArgument(1);
            GpuValidationProbe probe = new GpuValidationProbe(req, "amd64");
            created.add(probe);
            // 后续组仅需保持占用，不能覆盖第一组的 Pod 与日志。
            if (created.size() > 1) {
                probe.job.getMetadata().setUid("next-uid");
                api.get(probe.jobPath, probe.job);
            }
            return result("PENDING", probe.job.getMetadata().getUid());
        }).when(live).ensure(eq(api.client), any());
        new GpuValidationWorker(mapper, clients, inventory, live, tx).tick();
        return created.getFirst();
    }

    /** 日志读取连续失败仍保留原始证据。只在确认资源释放后允许下一组运行，恢复归档和清理分属两轮。 */
    @Test
    void logOutageDoesNotHoldReleasedSlotOrAllowEarlyDeletion() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            List<Group> groups = List.of(group("a", "node-a"), group("b", "node-a"), group("c", "node-a"));
            GpuValidationProbe probe = start(api, live, groups);
            probe.terminate(0, GpuValidationProbe.VALID);
            probe.publish(api);
            api.forbid(GpuValidationProbe.LOG);
            GpuValidationWorker resumed = new GpuValidationWorker(mapper, clients, inventory, live, tx);
            resumed.tick();
            GpuValidationRun first = mapper.latest("c", "a");
            assertThat(first.getJobUid()).isEqualTo(GpuValidationProbe.UID);
            assertThat(first.getEvidenceJson()).contains("PASSED", GpuValidationProbe.UUID);
            assertThat(first.getRecoveryMessage()).contains("日志");
            assertThat(first.isCleanupPending()).isFalse();
            assertThat(resumed.log("c", first.getId())).isEmpty();
            assertThatThrownBy(() -> resumed.retest("c", "a")).hasMessageContaining("恢复");

            // 重启后完全依赖数据库记录复核原身份，不缓存丢失的归档任务。
            GpuValidationWorker replica = new GpuValidationWorker(mapper, clients, inventory, live, tx);
            replica.tick();
            replica.tick();
            assertThat(mapper.latest("c", "b").getJobUid()).isEqualTo("next-uid");
            assertThat(mapper.latest("c", "c").getStatus()).isEqualTo("PENDING");
            assertThat(api.written("DELETE", probe.jobPath)).isNull();
            verify(live, times(2)).ensure(eq(api.client), any());

            api.get(GpuValidationProbe.LOG, "original-output");
            replica.tick();
            GpuValidationRun archived = mapper.latest("c", "a");
            assertThat(archived.getId()).isEqualTo(first.getId());
            assertThat(archived.getStatus()).isEqualTo("PASSED");
            assertThat(archived.isCleanupPending()).isTrue();
            assertThat(archived.getRecoveryMessage()).isNull();
            assertThat(replica.log("c", first.getId())).contains("original-output");
            assertThat(api.written("DELETE", probe.jobPath)).isNull();
            api.write("DELETE", probe.jobPath, 200, Map.of());
            replica.tick();
            assertThat(api.written("DELETE", probe.jobPath)).contains(GpuValidationProbe.UID, "Foreground");
            assertThat(mapper.latest("c", "c").getStatus()).isEqualTo("PENDING");
        }
    }

    /** 具备终止信息的容器不一定代表 Job 和 Pod 已释放，无法确认时保留集群执行槽。 */
    @Test
    void unconfirmedJobOrPodReleaseKeepsSlotEvenDuringLogOutage() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            GpuValidationProbe probe = start(api, live, List.of(group("a", "node-a"), group("b", "node-a")));
            probe.terminate(128, "/nvidia-cdi-hook: no such file or directory");
            probe.job.setStatus(null);
            probe.publish(api);
            api.forbid(GpuValidationProbe.LOG);
            GpuValidationWorker resumed = new GpuValidationWorker(mapper, clients, inventory, live, tx);
            resumed.tick();
            resumed.tick();
            assertThat(mapper.latest("c", "a").getRecoveryMessage()).contains("日志");
            assertThat(mapper.latest("c", "b").getStatus()).isEqualTo("PENDING");
            probe.terminate(41, "");
            probe.pod.getStatus().setPhase("Running");
            probe.publish(api);
            resumed.tick();
            assertThat(mapper.latest("c", "b").getStatus()).isEqualTo("PENDING");
            assertThat(api.written("DELETE", probe.jobPath)).isNull();
        }
    }

    /** 日志缺失后同名 Pod 被替换、记录消失或无法核对时，不能将别的日志归入原验收，也不能提前清理。 */
    @Test
    void archiveRetryCannotConsumeReplacementOrEraseOriginalEvidence() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            GpuValidationProbe probe = start(api, live, List.of(group("a", "node-a")));
            probe.terminate(0, GpuValidationProbe.VALID);
            probe.publish(api);
            GpuValidationWorker resumed = new GpuValidationWorker(mapper, clients, inventory, live, tx);
            resumed.tick();
            GpuValidationRun first = mapper.latest("c", "a");
            assertThat(first.getRecoveryMessage()).contains("日志");
            probe.pod.getMetadata().setUid("another-pod");
            probe.publish(api);
            api.get(GpuValidationProbe.LOG, "another-log");
            resumed.tick();
            assertThat(resumed.log("c", first.getId())).isEmpty();
            assertThat(mapper.latest("c", "a").isCleanupPending()).isFalse();
            api.absent(probe.jobPath);
            resumed.tick();
            assertThat(mapper.latest("c", "a").getEvidenceJson()).isEqualTo(first.getEvidenceJson());
            assertThat(api.written("DELETE", probe.jobPath)).isNull();
            verify(live, times(1)).ensure(eq(api.client), any());
        }
    }

    /** 创建后立即取得终态但未读到日志时，保留原身份。查询权限中断不能提前放行下一组。 */
    @Test
    void immediateCompletionStillNeedsReleaseProofAndCanArchiveAnEmptyLog() {
        when(inventory.current("c", client)).thenReturn(List.of(group("a", "node-a"), group("b", "node-a")));
        Result first = result("FAILED", "uid-a");
        first.setPodName("probe");
        first.setPodUid("pod-a");
        first.setLogPending(true);
        Result recovered = result("FAILED", "uid-a");
        recovered.setPodName("probe");
        recovered.setPodUid("pod-a");
        recovered.setLog("");
        when(jobs.observe(eq(client), any())).thenReturn(result("ABSENT", null), first, recovered, result("ABSENT", null));
        when(jobs.ensure(eq(client), any())).thenReturn(first, result("RUNNING", "uid-b"));
        when(jobs.released(eq(client), any())).thenThrow(new KubernetesClientException("simulated-private", 403, null))
                .thenReturn(true);
        worker.tick();
        GpuValidationRun original = mapper.latest("c", "a");
        assertThat(original.getJobUid()).isEqualTo("uid-a");
        assertThat(original.getFinishedAt()).isNull();
        assertThat(original.getEvidenceJson()).contains("pod-a", "logPending");
        assertThat(original.isCleanupPending()).isFalse();
        replica().tick();
        assertThat(mapper.latest("c", "b").getStatus()).isEqualTo("PENDING");
        assertThat(mapper.archivedLog("c", original.getId())).isNull();
        replica().tick();
        GpuValidationRun archived = mapper.latest("c", "a");
        assertThat(archived.getId()).isEqualTo(original.getId());
        assertThat(archived.getStatus()).isEqualTo("FAILED");
        assertThat(archived.isCleanupPending()).isTrue();
        assertThat(mapper.archivedLog("c", original.getId())).isEmpty();
        assertThat(mapper.latest("c", "b").getJobUid()).isEqualTo("uid-b");
        verify(jobs, never()).cleanup(any(), any());
    }

    /** 已选节点的 Pod 仍可能在创建容器，等待态不能展示为正在计算，也不能启动同一集群下一组。 */
    @Test
    void pendingContainerIsVisibleWithoutGivingUpItsExecutionSlot() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            GpuValidationProbe probe = start(api, live, List.of(group("a", "node-a"), group("b", "node-a")));
            probe.waiting("ContainerCreating", "simulated-private");
            probe.publish(api);
            GpuValidationWorker resumed = new GpuValidationWorker(mapper, clients, inventory, live, tx);
            resumed.tick();
            assertThat(mapper.latest("c", "a").getStatus()).isEqualTo("RUNNING");
            assertThat(mapper.latest("c", "b").getStatus()).isEqualTo("PENDING");
            GpuValidationView pending = resumed.list("c", "a").getFirst();
            assertThat(pending.getStatus()).isEqualTo("PENDING");
            assertThat(pending.getMessage()).contains("等待验收容器启动").doesNotContain("simulated-private");
            // 同一个 Pod 报告容器运行后，当前列表与历史记录才同时显示运行中。
            probe.running();
            probe.publish(api);
            resumed.tick();
            assertThat(resumed.list("c", "a").getFirst().getStatus()).isEqualTo("RUNNING");
            assertThat(resumed.list("c", null).getFirst().getStatus()).isEqualTo("RUNNING");
            verify(live, times(1)).ensure(eq(api.client), any());
        }
    }

    /** 两个实例在锁外同时确认原任务已经释放，重读在途记录后只允许启动一组。 */
    @Test
    void concurrentWorkersClaimOnlyOneSlotWhenAnArchiveIsDelayed() throws Exception {
        when(inventory.current("c", client)).thenReturn(List.of(
                group("a", "node-a"), group("b", "node-a"), group("c", "node-a")));
        Result pending = result("FAILED", "uid-a");
        pending.setPodName("probe");
        pending.setPodUid("pod-a");
        pending.setLogPending(true);
        when(jobs.observe(eq(client), any())).thenAnswer(call -> {
            GpuValidationJobDTO req = call.getArgument(1);
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            if (req.getJobUid() == null) {
                return result("ABSENT", null);
            }
            assertThat(req.getExpectedPodUid()).isEqualTo("pod-a");
            return pending;
        });
        when(jobs.ensure(eq(client), any())).thenReturn(pending, result("RUNNING", "uid-b"));
        worker.reconcile("c");
        CyclicBarrier confirmed = new CyclicBarrier(2);
        when(jobs.released(eq(client), any())).thenAnswer(call -> {
            // 两个推进事务都已提交，且没有持有集群行锁，才可能同时到达这里。
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            GpuValidationJobDTO req = call.getArgument(1);
            assertThat(req.getJobUid()).isEqualTo("uid-a");
            confirmed.await(10, TimeUnit.SECONDS);
            return true;
        });
        try (ThreadPoolExecutor workers = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("gpu-archive-race-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<?> left = workers.submit(() -> worker.reconcile("c"));
            Future<?> right = workers.submit(() -> replica().reconcile("c"));
            left.get(15, TimeUnit.SECONDS);
            right.get(15, TimeUnit.SECONDS);
        }
        assertThat(mapper.latest("c", "a").getRecoveryMessage()).contains("日志");
        assertThat(mapper.latest("c", "b").getJobUid()).isEqualTo("uid-b");
        assertThat(mapper.latest("c", "c").getStatus()).isEqualTo("PENDING");
        verify(jobs, times(2)).ensure(eq(client), any());
        verify(jobs, never()).cleanup(any(), any());
    }

    /** 推进事务回滚不能回滚已提交的选点，恢复原 Job 后必须另起事务清理归档对象。 */
    @Test
    void rollbackOfOneAdvanceKeepsTheCommittedAttemptForRecovery() {
        when(inventory.current("c", client)).thenReturn(List.of(group("a", "node-a")));
        Result observed = result("FAILED", "uid-a");
        observed.setLog("archived-output");
        when(jobs.observe(eq(client), any())).thenReturn(result("ABSENT", null), observed);
        when(jobs.ensure(eq(client), any())).thenThrow(new IllegalStateException("simulated-interruption"));
        assertThatThrownBy(() -> worker.reconcile("c")).isInstanceOf(IllegalStateException.class)
                .hasMessage("simulated-interruption");
        GpuValidationRun original = mapper.latest("c", "a");
        assertThat(original.getStatus()).isEqualTo("RUNNING");
        assertThat(original.getRequestJson()).contains(original.getId(), "node-a");
        assertThat(original.getJobUid()).isNull();
        // 已提交选点，但首次观测随推进事务回滚，此时没有容器运行的证据。
        assertThat(worker.list("c", "a").getFirst().getStatus()).isEqualTo("PENDING");
        assertThat(worker.list("c", null).getFirst().getStatus()).isEqualTo("PENDING");
        replica().reconcile("c");
        assertThat(mapper.history("c", "a")).extracting(GpuValidationRun::getId).containsExactly(original.getId());
        assertThat(mapper.archivedLog("c", original.getId())).isEqualTo("archived-output");
        verify(jobs, never()).cleanup(any(), any());
        when(jobs.cleanup(eq(client), any())).thenReturn(result("CLEANED", "uid-a"));
        replica().reconcile("c");
        assertThat(mapper.latest("c", "a").isCleanupPending()).isFalse();
        verify(jobs, times(1)).ensure(eq(client), any());
        verify(jobs, times(1)).cleanup(eq(client), any());
    }

    /** Kubernetes 响应全文不应进入恢复提示、归档证据或查询结果。 */
    @Test
    void rawKubernetesErrorsNeverReachDatabaseOrViews() {
        when(inventory.current("c", client)).thenReturn(List.of(group("g", "node-a")));
        when(jobs.observe(eq(client), any())).thenThrow(new KubernetesClientException("simulated-private", 403, null))
                .thenReturn(result("ABSENT", null));
        when(jobs.ensure(eq(client), any())).thenThrow(new KubernetesClientException("simulated-private", 422, null));
        worker.tick();
        assertThat(mapper.latest("c", "g").getRecoveryMessage()).contains("403").doesNotContain("simulated-private");
        assertThat(worker.list("c", "g").getFirst().getMessage()).doesNotContain("simulated-private");
        worker.tick();
        assertThat(mapper.latest("c", "g").getMessage()).contains("422").doesNotContain("simulated-private");
        assertThat(worker.list("c", "g").getFirst().getMessage()).doesNotContain("simulated-private");
    }

    /** 旧记录保留原文供存量兼容，结果接口仅返回可公开的错误类别。 */
    @Test
    void legacyDiagnosticsAreFilteredWhenReadingHistory() {
        Group original = group("a", "node-a");
        GpuValidationRun old = new GpuValidationRun();
        old.setStatus("BLOCKED");
        old.setMessage("ErrImagePull simulated-private");
        old.setRecoveryMessage("Kubernetes 操作待恢复（403）：simulated-private");
        String visible = GpuValidationWorker.view(original, old).getMessage();
        assertThat(visible).contains("ErrImagePull", "403").doesNotContain("simulated-private");
        assertThat(old.getMessage()).isEqualTo("ErrImagePull simulated-private");
        old.setStatus("PASSED");
        old.setMessage("代表节点的实际设备已完成 CUDA 运算并通过数值校验");
        old.setRecoveryMessage(null);
        assertThat(GpuValidationWorker.view(original, old).getMessage()).contains("CUDA", "结果正确");
    }

    /** 终止信息中的 CUDA 版本无效时，即使驱动、镜像与校验和都吻合也不能归档为通过。 */
    @Test
    void invalidRuntimeCannotBeArchivedAsSuccess() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            GpuValidationProbe probe = start(api, live, List.of(group("a", "node-a")));
            probe.terminate(0, GpuValidationProbe.VALID.replace("12040", "00000"));
            probe.publish(api);
            api.get(GpuValidationProbe.LOG, "original-log");
            new GpuValidationWorker(mapper, clients, inventory, live, tx).tick();
            assertThat(mapper.latest("c", "a").getStatus()).isEqualTo("BLOCKED");
            assertThat(mapper.latest("c", "a").getEvidenceJson()).doesNotContain("PASSED");
        }
    }

    /** 原始拉取报错不得进入展示消息或证据 JSON。 */
    @Test
    void startupDetailsStayOutOfEvidenceAndList() throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            GpuValidationProbe probe = start(api, live, List.of(group("a", "node-a")));
            probe.waiting("ErrImagePull", "simulated-private");
            probe.publish(api);
            GpuValidationWorker resumed = new GpuValidationWorker(mapper, clients, inventory, live, tx);
            resumed.tick();
            GpuValidationRun stored = mapper.latest("c", "a");
            assertThat(stored.getStatus()).isEqualTo("BLOCKED");
            assertThat(stored.getMessage()).contains("ErrImagePull").doesNotContain("simulated-private");
            assertThat(stored.getEvidenceJson()).doesNotContain("simulated-private");
            assertThat(resumed.list("c", "a").getFirst().getMessage()).doesNotContain("simulated-private");
        }
    }

    /** 自动重试只在再次确认目标节点有供给、但同一规格的卡已被占用时才适用。 */
    @ParameterizedTest
    @CsvSource({"0,true,WAITING", "1,true,BLOCKED", "0,false,BLOCKED"})
    void draShortageNeedsCurrentCapacityOnTheOriginalNode(long remaining, boolean ready, String expected) throws Exception {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            GpuValidationJobs live = spy(new GpuValidationJobs());
            Group initial = observedGroup(1, true);
            GpuValidationProbe probe = start(api, live, List.of(initial));
            probe.unscheduled("0/1 nodes are available: 1 cannot allocate all claims.");
            probe.publish(api);
            Group current = observedGroup(remaining, ready);
            assertThat(current.groupKey()).isEqualTo(initial.groupKey());
            when(inventory.current("c", api.client)).thenReturn(List.of(current));
            new GpuValidationWorker(mapper, clients, inventory, live, tx).tick();
            assertThat(mapper.latest("c", current.groupKey()).getStatus()).isEqualTo(expected);
        }
    }

    private Group observedGroup(long remaining, boolean ready) {
        NodeDTO node = new NodeDTO();
        node.setName("node-a");
        node.setStatus(ready ? "True" : "False");
        node.setOs("linux");
        node.setArch("amd64");
        node.setContainerRuntimeVersion("containerd://2.4.0");
        NodeGpuDTO gpu = new NodeGpuDTO();
        gpu.setDiscovery("REPORTED");
        gpu.setMode("WHOLE");
        NodeGpuDTO.Resource card = new NodeGpuDTO.Resource();
        card.setProduct("NVIDIA-GeForce-RTX-4090");
        card.setNominalGb(24L);
        card.setAllocatable(1L);
        card.setRemaining(remaining);
        gpu.getResources().put(GpuValidationJobsTest.KEY, card);
        node.setGpu(gpu);
        return GpuValidationGroups.build("c", List.of(node), null).getFirst();
    }

    /** 第三次自动重试后仍缺卡必须停止，手工复测使用新的尝试编号。 */
    @Test
    void boundedCapacityRetriesStillStopAfterThree() {
        when(inventory.current("c", client)).thenReturn(List.of(group("g", "node-a")));
        when(jobs.observe(eq(client), any())).thenReturn(result("ABSENT", null));
        when(jobs.ensure(eq(client), any())).thenAnswer(call -> {
            GpuValidationJobDTO req = call.getArgument(1);
            return result("WAITING_GPU", req.getAttemptKey());
        });
        when(jobs.cleanup(eq(client), any())).thenReturn(result("CLEANED", "uid"));
        for (int turn = 0; turn < 7; turn++) {
            worker.tick();
        }
        assertThat(mapper.history("c", "g")).extracting(GpuValidationRun::getRaceRetries).containsExactly(3, 2, 1, 0);
        assertThat(mapper.latest("c", "g").getStatus()).isEqualTo("BLOCKED");
        verify(jobs, times(4)).ensure(eq(client), any());
        assertThat(worker.retest("c", "g").getAttempt()).isEqualTo(5);
    }

    @Test void coldReadDoesNotStartAClusterScan() {
        assertThat(worker.recent("c")).isEmpty();
        verify(inventory).recent("c",client);
        verify(inventory,never()).current(anyString(),any());
    }
}
