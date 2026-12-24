package com.coding.platformapi.services;

import com.coding.data.mapper.auth.AuthorizationTargetMapper;
import com.coding.data.mapper.auth.AuthorizationTargetMapper.Target;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class AuthorizationTargetMapperTest {
    @Test void scopesMatchTheRoleAssignmentsAndAffectedPermission() throws Exception {
        var db = new JdbcDataSource();
        db.setURL("jdbc:h2:mem:rbacTargets;MODE=MySQL");
        var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), db));
        String resource = "mapper/auth/AuthorizationTargetMapper.xml";
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession();
             var statement = session.getConnection().createStatement()) {
            statement.execute("CREATE TABLE platform_user (id varchar(8), username varchar(10))");
            statement.execute("CREATE TABLE platform_user_role (user_id varchar(8), role_id varchar(8))");
            statement.execute("CREATE TABLE platform_user_tenant (user_id varchar(8), tenant_id varchar(8))");
            statement.execute("CREATE TABLE platform_user_tenant_role (user_id varchar(8), tenant_id varchar(8), role_id varchar(8))");
            statement.execute("CREATE TABLE platform_role_permission (role_id varchar(8), permission_id varchar(8))");
            statement.execute("INSERT INTO platform_user VALUES ('u','alice'), ('v','bob')");
            statement.execute("INSERT INTO platform_user_role VALUES ('u','admin')");
            statement.execute("INSERT INTO platform_user_tenant VALUES ('v','movie')");
            statement.execute("INSERT INTO platform_user_tenant_role VALUES ('v','movie','reader')");
            statement.execute("INSERT INTO platform_role_permission VALUES ('admin','read'),('reader','read')");
            var targets = session.getMapper(AuthorizationTargetMapper.class);
            assertThat(targets.username("u")).isEqualTo("alice");
            assertThat(targets.members("movie")).containsExactly(new Target("bob","movie"));
            assertThat(targets.holders("admin",null)).containsExactly(new Target("alice",null));
            assertThat(targets.holders(null,"read")).containsExactlyInAnyOrder(new Target("alice",null),new Target("bob","movie"));
        }
    }
}
