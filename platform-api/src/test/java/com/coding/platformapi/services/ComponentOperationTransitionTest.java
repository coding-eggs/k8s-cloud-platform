package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.PlatformMiddlewareOperation;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.Statement;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用实际 Mapper XML 回放工作线程、管理员和超时任务先后写回同一行的两种顺序。 */
class ComponentOperationTransitionTest {
    @ParameterizedTest
    @CsvSource({"RUNNING,SUCCESS,CANCELED", "RUNNING,SUCCESS,UNKNOWN", "RUNNING,CANCELED,SUCCESS",
            "RUNNING,UNKNOWN,FAILED", "PENDING,CANCELED,RUNNING", "PENDING,FAILED,RUNNING",
            "PENDING,RUNNING,RUNNING", "RUNNING,FAILED,SUCCESS", "RUNNING,PARTIAL,SUCCESS",
            "RUNNING,UNKNOWN,PARTIAL", "RUNNING,CANCELED,PARTIAL"})
    void firstTransitionWins(String before, String first, String late) throws Exception {
        DriverManagerDataSource source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (Connection observer = source.getConnection(); Statement setup = observer.createStatement()) {
            JdbcTemplate db = new JdbcTemplate(source);
            setup.execute("create table platform_component_operation(id bigint primary key, status varchar, message varchar)");
            db.update("insert into platform_component_operation(id,status) values(?,?)", 1L, before);
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformComponentOperationMapper.xml"));
            SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
            PlatformComponentOperationMapper mapper = session.getMapper(PlatformComponentOperationMapper.class);
            assertThat(mapper.updateById(change(first, "first"))).isOne();
            assertThat(mapper.updateById(change(late, "late"))).isZero();
            assertThat(db.queryForObject("select status from platform_component_operation", String.class)).isEqualTo(first);
            assertThat(db.queryForObject("select message from platform_component_operation", String.class)).isEqualTo("first");
        }
    }

    /** 中间件创建确认和超时回收也可能读到同一条进行中记录，迟到写入不可覆盖已确认的结果。 */
    @ParameterizedTest
    @CsvSource({"SUCCESS,UNKNOWN", "UNKNOWN,SUCCESS", "FAILED,UNKNOWN"})
    void middlewareCompletionDoesNotOverrideTheFirstOutcome(String first, String late) throws Exception {
        DriverManagerDataSource source = new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL");
        try (Connection observer = source.getConnection(); Statement setup = observer.createStatement()) {
            JdbcTemplate db = new JdbcTemplate(source);
            setup.execute("create table platform_middleware_operation(id bigint primary key, status varchar)");
            db.update("insert into platform_middleware_operation(id,status) values(?,?)", 1L, "PENDING");
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(source);
            factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformMiddlewareOperationMapper.xml"));
            SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
            PlatformMiddlewareOperationMapper mapper = session.getMapper(PlatformMiddlewareOperationMapper.class);
            PlatformMiddlewareOperation row = new PlatformMiddlewareOperation();
            row.setId(1L);
            row.setStatus(first);
            assertThat(mapper.updateById(row)).isOne();
            row.setStatus(late);
            assertThat(mapper.updateById(row)).isZero();
            assertThat(db.queryForObject("select status from platform_middleware_operation", String.class)).isEqualTo(first);
        }
    }

    private static PlatformComponentOperation change(String status, String message) {
        PlatformComponentOperation row = new PlatformComponentOperation();
        row.setId(1L);
        row.setStatus(status);
        row.setMessage(message);
        return row;
    }
}
