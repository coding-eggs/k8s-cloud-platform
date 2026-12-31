package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.WorkerExpansion;
import com.coding.data.mapper.system.WorkerExpansionMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证扩容任务及节点记录的持久化。 */
class WorkerExpansionPersistenceTest {
    private JdbcTemplate db;
    private TransactionTemplate tx;
    private WorkerExpansionMapper mapper;
    private WorkerExpansionService service;
    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    private final KubernetesClient client = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
    @SuppressWarnings("unchecked")
    private final Resource<Namespace> kubeSystem = mock(Resource.class);
    private final WorkerExpansion.Host a = new WorkerExpansion.Host("wk-a", "10.0.0.2", "ops", 22);
    private final WorkerExpansion.Host b = new WorkerExpansion.Host("wk-b", "10.0.0.3", "ops", 22);
    private final WorkerExpansion.Request request = new WorkerExpansion.Request("a", List.of(a,b));

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach void setup() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("""
            CREATE TABLE platform_worker_expansion(job_id VARCHAR PRIMARY KEY, cluster_id VARCHAR, cluster_uid VARCHAR,
                baseline_uids TEXT, started_at BIGINT, deadline BIGINT, checked_at BIGINT, error VARCHAR)
            """);
        db.execute("""
            CREATE TABLE platform_worker_registration(job_id VARCHAR NOT NULL,
                cluster_uid VARCHAR,name VARCHAR,ip VARCHAR,ssh_user VARCHAR,ssh_port INT,phase VARCHAR,node_uid VARCHAR,
                claimed_name VARCHAR GENERATED ALWAYS AS (CASE phase WHEN 'READY' THEN NULL WHEN 'CANCELLED' THEN NULL ELSE name END),
                claimed_ip VARCHAR GENERATED ALWAYS AS (CASE phase WHEN 'READY' THEN NULL WHEN 'CANCELLED' THEN NULL ELSE ip END),
                PRIMARY KEY(job_id,name), UNIQUE(cluster_uid,claimed_name), UNIQUE(cluster_uid,claimed_ip), UNIQUE(cluster_uid,node_uid))
            """);
        Configuration cfg = new Configuration();
        cfg.setMapUnderscoreToCamelCase(true);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setConfiguration(cfg);
        factory.setMapperLocations(new ClassPathResource("mapper/system/WorkerExpansionMapper.xml"));
        mapper = new SqlSessionTemplate(factory.getObject()).getMapper(WorkerExpansionMapper.class);
        tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        service = new WorkerExpansionService(mapper, clients, tx);
        when(clients.getAdminClient("a")).thenReturn(client);
        NonNamespaceOperation<Namespace, NamespaceList, Resource<Namespace>> namespaces = client.namespaces();
        doReturn(kubeSystem).when(namespaces).withName("kube-system");
        when(kubeSystem.get()).thenReturn(namespace("physical-a"));
        when(client.nodes().list()).thenReturn(new NodeListBuilder().build());
    }

    private Namespace namespace(String uid) {
        return new NamespaceBuilder().withNewMetadata().withName("kube-system").withUid(uid).endMetadata().build();
    }

    private Node node(WorkerExpansion.Host host) {
        return new NodeBuilder().withNewMetadata().withName(host.name()).withUid("uid-" + host.name())
                .withCreationTimestamp(Instant.now().toString()).endMetadata().withNewStatus()
                .addNewAddress().withType("InternalIP").withAddress(host.ip()).endAddress()
                .addNewCondition().withType("Ready").withStatus("True").endCondition().endStatus().build();
    }

    @Test void backgroundObservationPersistsPartialJoinAndRetryAcrossReopen() {
        String job = service.create(request).getFirst().jobId();
        WorkerExpansion.Target target = new WorkerExpansion.Target("a", job);
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withItems(node(a)).build());
        db.update("UPDATE platform_worker_expansion SET checked_at=0");
        service.reconcile();
        WorkerExpansionService reopened = new WorkerExpansionService(mapper, clients, tx);
        assertThat(reopened.list("a")).extracting(WorkerExpansion.Status::phase).containsExactly("READY","WAITING");
        assertThat(reopened.list("b")).isEmpty();
        assertThatThrownBy(() -> reopened.recheck(new WorkerExpansion.Target("b",job))).isInstanceOf(CloudPlatformException.class);
        when(clients.getAdminClient("a")).thenThrow(new IllegalStateException("offline"));
        db.update("UPDATE platform_worker_expansion SET checked_at=0,deadline=1");
        reopened.reconcile();
        assertThat(reopened.list("a").getLast().phase()).isEqualTo("TIMEOUT");
        assertThat(reopened.list("a").getLast().error()).isNotBlank();
        doReturn(client).when(clients).getAdminClient("a");
        when(client.nodes().list()).thenReturn(new NodeListBuilder().withItems(node(a),node(b)).build());
        when(kubeSystem.get()).thenReturn(namespace("wrong-cluster"));
        List<WorkerExpansion.Status> wrong = tx.execute(ignored -> reopened.recheck(target));
        assertThat(wrong.getLast().error()).contains("集群身份");
        assertThat(wrong.getLast().phase()).isEqualTo("WAITING");
        when(kubeSystem.get()).thenReturn(namespace("physical-a"));
        assertThat(tx.execute(ignored -> reopened.recheck(target)).getLast().nodeUid()).isEqualTo("uid-wk-b");
    }

    @Test void concurrentRegistrationsCannotShareNameOrAddressAndFailedBatchRollsBack() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(2, 2, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(2), Thread.ofPlatform().name("test-WorkerExpansionPersistenceTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            Future<Boolean> first = pool.submit(() -> register(barrier));
            Future<Boolean> second = pool.submit(() -> register(barrier));
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true,false);
        }
        assertThat(db.queryForObject("SELECT count(*) FROM platform_worker_expansion", Integer.class)).isOne();
        assertThat(service.list("a")).hasSize(2);
        // 按名称先写入空闲主机，第二台才触发 IP 冲突，确保无外键时仍能整批回滚。
        WorkerExpansion.Host free = new WorkerExpansion.Host("aa-free", "10.0.0.4", "ops", 22);
        WorkerExpansion.Host conflict = new WorkerExpansion.Host("different", b.ip(), "ops", 22);
        assertThatThrownBy(() -> service.create(new WorkerExpansion.Request("a", List.of(free, conflict))))
                .isInstanceOf(CloudPlatformException.class);
        assertThat(db.queryForObject("SELECT count(*) FROM platform_worker_expansion", Integer.class)).isOne();
        assertThat(db.queryForObject("SELECT count(*) FROM platform_worker_registration", Integer.class)).isEqualTo(2);
        // 列表按任务联查，看不到没有父任务的登记，需直接核对登记表。
        assertThat(db.queryForObject("""
                SELECT count(*) FROM platform_worker_registration r
                LEFT JOIN platform_worker_expansion j ON r.job_id = j.job_id
                WHERE j.job_id IS NULL
                """, Integer.class)).isZero();
    }

    private boolean register(CyclicBarrier barrier) throws Exception {
        barrier.await(5, TimeUnit.SECONDS);
        try { service.create(request); return true; }
        catch (CloudPlatformException conflict) { return false; }
    }
}
