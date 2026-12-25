package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.io.Resources;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSession;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证多个执行方竞争与过期结果回写的边界。 */
class AppDependencyInitClaimTest {
    @Test
    void peerStartupAndLateWorkerDoNotOverwriteAnotherAttempt() throws Exception {
        UnpooledDataSource db =
                new UnpooledDataSource("org.h2.Driver", "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL", "sa", "");
        Configuration config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String mapper = "mapper/system/PlatformAppDependencyMapper.xml";
        try (InputStream xml = Resources.getResourceAsStream(mapper)) {
            new XMLMapperBuilder(xml, config, mapper, config.getSqlFragments()).parse();
        }
        SqlSessionFactory factory = new SqlSessionFactoryBuilder().build(config);
        try (SqlSession first = factory.openSession(true); SqlSession peer = factory.openSession(true);
             Statement sql = first.getConnection().createStatement()) {
            sql.execute("CREATE TABLE platform_app_dependency (id BIGINT PRIMARY KEY, init_status VARCHAR(16), "
                    + "init_attempt_id CHAR(36), init_hash VARCHAR(64), init_log TEXT, updated_at TIMESTAMP)");
            sql.execute("INSERT INTO platform_app_dependency (id) VALUES (1)");
            PlatformAppDependencyMapper a = first.getMapper(PlatformAppDependencyMapper.class);
            PlatformAppDependencyMapper b = peer.getMapper(PlatformAppDependencyMapper.class);
            assertThat(a.startInit(1L, "initial-queue")).isOne();
            assertThat(a.claimQueuedInit(1L, "initial-queue", "initial-run")).isOne();
            assertThat(b.failStaleInit("restart")).isZero();
            assertThat(b.startInit(1L, "competing")).isZero();

            sql.execute("UPDATE platform_app_dependency SET updated_at = TIMESTAMPADD(MINUTE, -16, CURRENT_TIMESTAMP)");
            assertThat(b.failStaleInit("expired")).isOne();
            assertThat(b.startInit(1L, "retry-queue")).isOne();
            assertThat(a.claimQueuedInit(1L, "initial-queue", "late-start")).isZero();
            assertThat(b.claimQueuedInit(1L, "retry-queue", "retry-run")).isOne();
            assertThat(a.finishInit(1L, "initial-run", "FAILED", null, "late result")).isZero();
            assertThat(b.finishInit(1L, "retry-run", "SUCCESS", "digest", "done")).isOne();
        }
    }
}
