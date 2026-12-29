package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformPipelineRunLogMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.util.TestPropertyValues;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.config.CronTask;
import org.springframework.scheduling.config.ScheduledTask;
import org.springframework.scheduling.config.ScheduledTaskHolder;
import org.springframework.scheduling.support.NoOpTaskScheduler;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.time.Duration;
import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 从 Spring 注册的定时入口执行真实 Mapper，验证清理事务、下次调度重试及失败日志。 */
class PipelineRetentionTransactionTest {

    @EnableScheduling
    @EnableTransactionManagement
    @ComponentScan(basePackageClasses = PipelineRetentionService.class, resourcePattern = "PipelineRetention*.class")
    static class RetentionConfig {
    }

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
    private EmbeddedDatabase database;
    private JdbcTemplate jdbc;

    @BeforeEach
    void setUp() throws Exception {
        database = new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2).build();
        jdbc = new JdbcTemplate(database);
        jdbc.execute("""
                CREATE TABLE platform_pipeline_run (
                    id VARCHAR PRIMARY KEY, pipeline_id VARCHAR, cluster_id VARCHAR, namespace VARCHAR,
                    run_name VARCHAR, status VARCHAR, reason VARCHAR, triggered_by VARCHAR, start_time VARCHAR,
                    completion_time VARCHAR, steps_json VARCHAR, created_at TIMESTAMP, parent_run_id VARCHAR,
                    attempt_no INT, deploy_status VARCHAR)
                """);
        jdbc.execute("CREATE TABLE platform_pipeline_run_log (run_id VARCHAR, content VARCHAR)");
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(database);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformPipelineRunMapper.xml"),
                new ClassPathResource("mapper/system/PlatformPipelineRunLogMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());

        // 同一数据源承载两个 Mapper 的写入，事务边界由生产服务的注解决定。
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(database));
        context.registerBean(PlatformPipelineRunMapper.class,
                () -> session.getMapper(PlatformPipelineRunMapper.class));
        context.registerBean(PlatformPipelineRunLogMapper.class,
                () -> session.getMapper(PlatformPipelineRunLogMapper.class));
        // 只注册任务，由测试逐次触发，避免真实时钟干扰失败和重试之间的断言。
        context.register(RetentionConfig.class, NoOpTaskScheduler.class);
    }

    @AfterEach
    void close() {
        context.close();
        database.shutdown();
    }

    /** 校验只有一个清理任务，并沿 Spring 实际注册的入口调用。 */
    private Runnable scheduledCleanup(String expectedCron) {
        context.refresh();
        Set<ScheduledTask> tasks = context.getBean(ScheduledTaskHolder.class).getScheduledTasks();
        assertThat(tasks).hasSize(1);
        CronTask task = (CronTask) tasks.iterator().next().getTask();
        assertThat(task.getExpression()).isEqualTo(expectedCron);
        return task.getRunnable();
    }

    private void insertRun(String id, String completedAt, String deployStatus) {
        jdbc.update("INSERT INTO platform_pipeline_run (id, completion_time, deploy_status) VALUES (?, ?, ?)",
                id, completedAt, deployStatus);
        jdbc.update("INSERT INTO platform_pipeline_run_log VALUES (?, ?)", id, "log-" + id);
    }

    /** 仅在 H2 中用额外约束拒绝第二次删除，第一条删除日志的 SQL 可以正常执行。 */
    private void blockRunDeletion() {
        insertRun("private-run-id", "2001-01-01T00:00:00Z", null);
        jdbc.execute("CREATE TABLE deletion_guard (run_id VARCHAR REFERENCES platform_pipeline_run(id))");
        jdbc.update("INSERT INTO deletion_guard VALUES (?)", "private-run-id");
    }

    /** 后一步失败时保留整个批次的运行和日志，解除故障后下一次调度可以一起清理。 */
    @Test
    void failedRunDeletionRollsBackAllLogsUntilNextSchedule() {
        Runnable cleanup = scheduledCleanup("0 17 3 * * *");
        blockRunDeletion();
        insertRun("other", "2002-01-01T00:00:00Z", "SUCCEEDED");

        cleanup.run();

        assertThat(jdbc.queryForList("SELECT id FROM platform_pipeline_run", String.class))
                .containsExactlyInAnyOrder("private-run-id", "other");
        assertThat(jdbc.queryForList("SELECT content FROM platform_pipeline_run_log", String.class))
                .containsExactlyInAnyOrder("log-private-run-id", "log-other");

        jdbc.update("DELETE FROM deletion_guard");
        cleanup.run();
        assertThat(jdbc.queryForList("SELECT id FROM platform_pipeline_run", String.class)).isEmpty();
        assertThat(jdbc.queryForList("SELECT run_id FROM platform_pipeline_run_log", String.class)).isEmpty();
    }

    /** 一个调度周期只报告一次失败，保留异常类型，省略数据库异常正文、参数和堆栈。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failureLogOmitsSqlAndRunDetails(CapturedOutput output) {
        Runnable cleanup = scheduledCleanup("0 17 3 * * *");
        blockRunDeletion();

        cleanup.run();

        assertThat(output.getAll()).containsOnlyOnce("流水线运行保留清理失败")
                .contains("DataIntegrityViolationException")
                .doesNotContain("platform_pipeline_run", "private-run-id", "DELETION_GUARD", "Mapper.xml")
                .doesNotContain("Caused by:", "SQL statement:", "PipelineRetentionScheduler.java:");
    }

    /** 默认保留 90 天，尚未完成、等待部署和部署中的运行始终跳过。 */
    @Test
    void onlyExpiredCompletedRunsAndTheirLogsAreDeleted() {
        Runnable cleanup = scheduledCleanup("0 17 3 * * *");
        Instant now = Instant.now();
        String expired = now.minus(Duration.ofDays(91)).toString();
        insertRun("old", expired, null);
        insertRun("recent", now.minus(Duration.ofDays(89)).toString(), null);
        insertRun("running", null, null);
        insertRun("waiting", expired, "WAITING");
        insertRun("deploying", expired, "DEPLOYING");

        cleanup.run();

        assertThat(jdbc.queryForList("SELECT id FROM platform_pipeline_run", String.class))
                .containsExactlyInAnyOrder("recent", "running", "waiting", "deploying");
        assertThat(jdbc.queryForList("SELECT run_id FROM platform_pipeline_run_log", String.class))
                .containsExactlyInAnyOrder("recent", "running", "waiting", "deploying");
    }

    /** 自定义调度和保留期生效，空批次不会影响下一轮。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void emptyBatchAndConfiguredScheduleWorkAcrossInvocations(CapturedOutput output) {
        TestPropertyValues.of("platform.pipeline.log.retention-cron=0 25 4 * * *",
                "platform.pipeline.log.retention-days=7").applyTo(context);
        Runnable cleanup = scheduledCleanup("0 25 4 * * *");
        cleanup.run();

        insertRun("expired", Instant.now().minus(Duration.ofDays(8)).toString(), null);
        cleanup.run();

        assertThat(jdbc.queryForList("SELECT id FROM platform_pipeline_run", String.class)).isEmpty();
        assertThat(jdbc.queryForList("SELECT run_id FROM platform_pipeline_run_log", String.class)).isEmpty();
        assertThat(output.getAll()).doesNotContain("流水线运行保留清理失败");
    }
}
