package com.coding.auth.config;

import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.models.system.SecurityUser;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.util.ReflectionTestUtils;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证登录后用户信息更新的目标范围。 */
class LoginSuccessHandlerTest {

    @Test
    void loginUpdatesOnlyTheMatchingUserInTheConfiguredSchema() throws Exception {
        try (SingleConnectionDataSource ds = new SingleConnectionDataSource("jdbc:h2:mem:login;MODE=MySQL", true)) {
            JdbcTemplate db = new JdbcTemplate(ds);
            // 两个库都有同名用户，误写默认库时 SQL 也会成功。
            for (String schema : List.of("k8s_cloud_platform", "custom_auth")) {
                db.execute("create schema " + schema);
                db.execute("create table " + schema + ".platform_user (username varchar primary key, last_login_at timestamp)");
                db.execute("insert into " + schema + ".platform_user (username) values ('alice'), ('bob')");
            }
            db.execute("set schema custom_auth");
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(ds);
            factory.setMapperLocations(new ClassPathResource("mapper/auth/PlatformUserMapper.xml"));
            PlatformUserMapper mapper = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformUserMapper.class);
            LoginSuccessHandler handler = new LoginSuccessHandler();
            ReflectionTestUtils.setField(handler, "userMapper", mapper);
            ReflectionTestUtils.setField(handler, "jsonMapper", JsonMapper.builder().build());
            SecurityUser user = new SecurityUser("alice", "", true, true, true, true, List.of(),
                    "user-1", "Alice", null, (byte) 1, "LOCAL", "LOCAL");

            handler.onAuthenticationSuccess(new MockHttpServletRequest(), new MockHttpServletResponse(),
                    UsernamePasswordAuthenticationToken.authenticated(user, null, user.getAuthorities()));

            assertThat(db.queryForList("select username from custom_auth.platform_user where last_login_at is not null",
                    String.class)).containsExactly("alice");
            assertThat(db.queryForObject("select count(last_login_at) from k8s_cloud_platform.platform_user",
                    Integer.class)).isZero();
        }
    }
}
