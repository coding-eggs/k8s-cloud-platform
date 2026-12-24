package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformPipelineRun;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PipelineWorkspaceReferenceConcurrencyTest {
    @Test
    void deletionWaitsForTheRetryAndReadsItsCommittedReference() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        var db = new JdbcTemplate(ds);
        db.execute("""
                create table platform_pipeline_run (namespace_retired boolean default false,
                  id varchar primary key, run_name varchar unique, pipeline_id varchar, cluster_id varchar,
                  namespace varchar, canvas_json text, status varchar, reason varchar, triggered_by varchar,
                  parent_run_id varchar, attempt_no int, retry_from_node varchar, masked_nodes_json text,
                  reused_nodes_json text, workspace_pvc varchar, source_json text, tenant_id varchar,
                  parameters_json text, deploy_status varchar)
                """);
        db.execute("create table platform_pipeline_run_log (run_id varchar)");
        db.update("insert into platform_pipeline_run (id,run_name,status,cluster_id,namespace,workspace_pvc) "
                + "values ('parent','first','FAILED','c','ns','ws'), ('other','other','FAILED','c','other-ns','ws')");
        var factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformPipelineRunMapper.xml"),
                new ClassPathResource("mapper/system/PlatformPipelineRunLogMapper.xml"));
        var sql = new SqlSessionTemplate(factory.getObject());
        var runs = sql.getMapper(PlatformPipelineRunMapper.class);
        var writer = new PipelineRunRecordWriter(runs, sql.getMapper(PlatformPipelineRunLogMapper.class));
        var tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
        var child = new PlatformPipelineRun();
        child.setId("child");
        child.setParentRunId("parent");
        child.setRunName("retry");
        child.setStatus("RUNNING");
        child.setClusterId("c");
        child.setNamespace("ns");
        child.setWorkspacePvc("ws");

        try (var worker = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1), Thread.ofPlatform().name("test-PipelineWorkspaceReferenceConcurrencyTest-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            var deleting = new CountDownLatch(1);
            var parentDeletion = tx.execute(status -> {
                writer.insertRetry("first", child);
                var result = worker.submit(() -> {
                    deleting.countDown();
                    return tx.execute(ignored -> writer.deleteHistory("parent"));
                });
                try {
                    assertThat(deleting.await(5, TimeUnit.SECONDS)).isTrue();
                    assertThatThrownBy(() -> result.get(150, TimeUnit.MILLISECONDS))
                            .isInstanceOf(TimeoutException.class);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                return result;
            });
            assertThat(parentDeletion.get(5, TimeUnit.SECONDS)).isTrue();
        }
        assertThat(runs.hasWorkspaceReference("c", "ns", "ws")).isTrue();
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> writer.insertRetry("first", child)))
                .isInstanceOf(CloudPlatformException.class);
        db.update("update platform_pipeline_run set status='FAILED' where id='child'");
        assertThat(runs.hasWorkspaceReference("c", "ns", "ws")).isTrue();
        tx.executeWithoutResult(status -> writer.deleteHistory("child"));
        assertThat(runs.hasWorkspaceReference("c", "ns", "ws")).isFalse();
        assertThat(runs.hasWorkspaceReference("c", "other-ns", "ws")).isTrue();
    }
}
