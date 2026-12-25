package com.coding.k8sserver.pipeline;

import com.coding.common.models.k8s.ResourceType;
import com.coding.common.models.pipeline.PipelineGitCommit;
import com.coding.common.models.pipeline.PipelineRunSnapshotDTO;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.pipelinerun.PipelineRunOperations;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Two Spring application contexts share only the database. MySQL runs require a dedicated empty schema. */
class PipelineArchiveConcurrencyTest {
    /** 用多个执行方同时归档，区分同一运行的串行保护和不同运行间的独立性。 */
    @Test
    void replicasSerializeOneRunWhileAnotherArchivesIndependently() throws Exception {
        String mysqlUrl = System.getenv("PIPELINE_ARCHIVE_TEST_MYSQL_URL");
        String url = mysqlUrl == null ? "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1" : mysqlUrl;
        String user = mysqlUrl == null ? "sa" : System.getenv("PIPELINE_ARCHIVE_TEST_MYSQL_USER");
        String password = mysqlUrl == null ? "" : System.getenv("PIPELINE_ARCHIVE_TEST_MYSQL_PASSWORD");
        try (AnnotationConfigApplicationContext first = replica(url, user, password); AnnotationConfigApplicationContext peer = replica(url, user, password);
             ThreadPoolExecutor workers = new ThreadPoolExecutor(3, 3, 0L, TimeUnit.MILLISECONDS,
                     new ArrayBlockingQueue<>(3), Thread.ofPlatform().name("test-PipelineArchiveConcurrencyTest-", 0).factory(),
                     new ThreadPoolExecutor.AbortPolicy())) {
            JdbcTemplate db = new JdbcTemplate(first.getBean(DataSource.class));
            db.execute("""
                    CREATE TABLE platform_pipeline_run (
                      id VARCHAR(64) PRIMARY KEY, run_name VARCHAR(253) NOT NULL UNIQUE, status VARCHAR(32) NOT NULL,
                      reason VARCHAR(1024), start_time VARCHAR(64), completion_time VARCHAR(64),
                      steps_json TEXT, artifacts_json TEXT, run_yaml TEXT, canvas_json TEXT, source_json TEXT)
                    """);
            db.execute("""
                    CREATE TABLE platform_pipeline_run_log (
                      id VARCHAR(64) PRIMARY KEY, run_id VARCHAR(64) NOT NULL, node_name VARCHAR(253) NOT NULL,
                      content TEXT, truncated TINYINT, size_bytes INT, UNIQUE (run_id, node_name))
                    """);
            db.update("INSERT INTO platform_pipeline_run (id, run_name, status) VALUES ('a','a','RUNNING'),('b','b','RUNNING')");
            db.update("UPDATE platform_pipeline_run SET canvas_json=?, source_json=? WHERE id='a'",
                    "{\"nodes\":[{\"id\":\"build\",\"type\":\"git\",\"config\":{\"repo\":\"repo.git\"}}]}",
                    "[{\"nodeId\":\"build\",\"repo\":\"repo.git\",\"baseKind\":\"parent\"}]");
            PipelineArchiveService firstArchive = first.getBean(PipelineArchiveService.class);
            PipelineArchiveService peerArchive = peer.getBean(PipelineArchiveService.class);
            TransactionTemplate firstTx = new TransactionTemplate(first.getBean(DataSourceTransactionManager.class));
            CountDownLatch contenders = new CountDownLatch(2);
            CountDownLatch locked = new CountDownLatch(1);
            CountDownLatch finish = new CountDownLatch(1);
            Future<String> firstRun = workers.submit(() -> firstTx.execute(tx -> {
                // Hold A at the first statement of the archive transaction while the peer writes B.
                first.getBean(PlatformPipelineRunMapper.class).lockForArchive("a");
                locked.countDown();
                await(finish);
                return firstArchive.persist(snapshot("a", "SUCCEEDED", "complete log"));
            }));
            try {
                await(locked);
                Future<?> lateCancel = workers.submit(() -> {
                    contenders.countDown();
                    peerArchive.persistLogs(snapshot("a", "RUNNING", "partial log"));
                });
                Future<String> lateFinish = workers.submit(() -> {
                    contenders.countDown();
                    return peerArchive.persist(snapshot("a", "FAILED", "late log"));
                });
                await(contenders);
                assertThatThrownBy(() -> lateCancel.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);
                assertThatThrownBy(() -> lateFinish.get(200, TimeUnit.MILLISECONDS)).isInstanceOf(TimeoutException.class);

                // Exercise the normal finisher even when called by a transactional caller.
                PipelineRunOperations ops = peer.getBean(PipelineRunOperations.class);
                when(ops.snapshot("cluster", "ns", "b", 1024)).thenAnswer(invocation -> {
                    assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                    return snapshot("b", "SUCCEEDED", "other log");
                });
                new TransactionTemplate(peer.getBean(DataSourceTransactionManager.class)).executeWithoutResult(tx -> {
                    assertThat(peer.getBean(PipelineRunFinisher.class).finish("cluster", "ns", "b", false)).isTrue();
                });
                assertThat(db.queryForObject("SELECT status FROM platform_pipeline_run WHERE id='b'", String.class))
                        .isEqualTo("SUCCEEDED");

                finish.countDown();
                assertThat(firstRun.get(10, TimeUnit.SECONDS)).isEqualTo("SUCCEEDED");
                lateCancel.get(10, TimeUnit.SECONDS);
                assertThat(lateFinish.get(10, TimeUnit.SECONDS)).isEqualTo("SUCCEEDED");
                assertThat(peerArchive.markLost("a")).isFalse();
                assertThat(db.queryForObject("SELECT content FROM platform_pipeline_run_log WHERE run_id='a'", String.class))
                        .isEqualTo("complete log");
                assertThat(db.queryForObject("SELECT source_json FROM platform_pipeline_run WHERE id='a'", String.class))
                        .contains("\"baseKind\":\"parent\"", "\"message\":\"complete log\"");
            } finally {
                finish.countDown();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static PipelineRunSnapshotDTO snapshot(String name, String status, String log) {
        return new PipelineRunSnapshotDTO("cluster", "ns", name, status, null, null, null,
                List.of(new PipelineRunSnapshotDTO.StepLog("build", status, log, false, log.length(), null,
                        new PipelineGitCommit("a".repeat(40), log))), null);
    }

    private static AnnotationConfigApplicationContext replica(String url, String user, String password) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.registerBean(DataSource.class, () -> new DriverManagerDataSource(url, user, password));
        context.register(Replica.class, PipelineArchiveService.class);
        context.refresh();
        return context;
    }

    /** 模拟参与同一归档操作的服务副本。 */
    @TestConfiguration(proxyBeanMethods = false)
    @EnableTransactionManagement
    static class Replica {
        @Bean DataSourceTransactionManager transactionManager(DataSource db) {
            return new DataSourceTransactionManager(db);
        }

        @Bean SqlSessionTemplate sqlTemplate(DataSource db) throws Exception {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(db);
            factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformPipelineRunMapper.xml"),
                    new ClassPathResource("mapper/system/PlatformPipelineRunLogMapper.xml"));
            SqlSessionFactory sessionFactory = factory.getObject();
            return new SqlSessionTemplate(sessionFactory);
        }

        @Bean PlatformPipelineRunMapper runs(SqlSessionTemplate sql) {
            return sql.getMapper(PlatformPipelineRunMapper.class);
        }

        @Bean PlatformPipelineRunLogMapper logs(SqlSessionTemplate sql) {
            return sql.getMapper(PlatformPipelineRunLogMapper.class);
        }

        @Bean PipelineRunOperations operations() {
            return mock(PipelineRunOperations.class);
        }

        @Bean PipelineRunFinisher finisher(PipelineRunOperations operations, PipelineArchiveService archive) {
            KubernetesOperationsFactory factory = mock(KubernetesOperationsFactory.class);
            doReturn(operations).when(factory).getAdminNamespacedOperation(ResourceType.PIPELINE_RUN, "cluster");
            return new PipelineRunFinisher(factory, archive, 1024);
        }
    }
}
