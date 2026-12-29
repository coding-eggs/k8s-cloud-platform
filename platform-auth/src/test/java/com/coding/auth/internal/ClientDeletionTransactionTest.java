package com.coding.auth.internal;

import com.coding.auth.client.PlatformClientSettings;
import com.coding.auth.controller.InternalClientController;
import com.coding.auth.controller.InternalClientController.IdRequest;
import com.coding.auth.repository.ClientAdminJdbcRepository;
import com.coding.auth.service.ClientAdminService;
import com.coding.auth.service.ClientSecretSealer;
import com.coding.common.audit.AuditAction;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.JwtPermissionResolver;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformAuditLogMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabase;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseBuilder;
import org.springframework.jdbc.datasource.embedded.EmbeddedDatabaseType;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2RefreshToken;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.JdbcOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.OAuth2Authorization;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsent;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.junit.jupiter.web.SpringJUnitWebConfig;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 从内部安全链进入真实 Service 事务，直接检查删除提交、回滚以及独立审计的落库结果。 */
@SpringJUnitWebConfig(ClientDeletionTransactionTest.DeletionConfig.class)
@TestPropertySource(properties = "platform.internal.jwt.audiences=" + InternalSliceConfig.AUDIENCE)
class ClientDeletionTransactionTest {

    /** 复用已有安全链和审计切面。注册、授权、同意和审计共用同一个隔离的 H2 数据源。 */
    @Configuration
    @EnableTransactionManagement
    static class DeletionConfig extends InternalSliceConfig {

        @Bean(destroyMethod = "shutdown")
        EmbeddedDatabase database() {
            String root = "org/springframework/security/oauth2/server/authorization/";
            return new EmbeddedDatabaseBuilder().generateUniqueName(true).setType(EmbeddedDatabaseType.H2)
                    .addScript(root + "client/oauth2-registered-client-schema.sql")
                    .addScript(root + "oauth2-authorization-consent-schema.sql")
                    .addScript(root + "oauth2-authorization-schema.sql")
                    .addScript("client-deletion-test.sql").build();
        }

        @Bean
        JdbcTemplate jdbcTemplate() {
            return new JdbcTemplate(database());
        }

        @Bean
        DataSourceTransactionManager transactionManager() {
            return new DataSourceTransactionManager(database());
        }

        @Bean
        JdbcRegisteredClientRepository jdbcRegisteredClientRepository() {
            return new JdbcRegisteredClientRepository(jdbcTemplate());
        }

        @Override
        @Bean
        ClientAdminService clientAdminService() {
            ClientAdminJdbcRepository admin = new ClientAdminJdbcRepository(jdbcTemplate());
            return new ClientAdminService(jdbcRegisteredClientRepository(), admin,
                    mock(PasswordEncoder.class), mock(ClientSecretSealer.class));
        }

        @Override
        @Bean
        PlatformAuditLogMapper platformAuditLogMapper() {
            SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
            factory.setDataSource(database());
            factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformAuditLogMapper.xml"));
            try {
                return new SqlSessionTemplate(factory.getObject()).getMapper(PlatformAuditLogMapper.class);
            } catch (Exception e) {
                throw new IllegalStateException("测试审计 Mapper 初始化失败", e);
            }
        }
    }

    @Autowired
    private JdbcTemplate db;
    @Autowired
    private JdbcRegisteredClientRepository clients;
    @Autowired
    private WebApplicationContext context;
    private MockMvc mvc;

    @BeforeEach
    void prepare() {
        mvc = InternalSliceConfig.mockMvc(context);
        releaseConstraints();
        db.update("DELETE FROM oauth2_authorization_consent");
        db.update("DELETE FROM oauth2_authorization");
        db.update("DELETE FROM oauth2_registered_client");
        db.update("DELETE FROM platform_audit_log");
    }

    private void releaseConstraints() {
        db.update("DELETE FROM keep_consent");
        db.update("DELETE FROM keep_authorization");
        db.update("DELETE FROM keep_registration");
    }

    private RegisteredClient register(String id, boolean enabled, boolean builtin) {
        RegisteredClient client = RegisteredClient.withId(id).clientId("external-" + id)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(AuthorizationGrantType.REFRESH_TOKEN)
                .clientSettings(ClientSettings.builder().setting(PlatformClientSettings.ENABLED_KEY, enabled)
                        .setting(PlatformClientSettings.BUILTIN_KEY, builtin).build())
                .redirectUri("https://client.example.invalid/callback").scope("openid").build();
        clients.save(client);
        return client;
    }

    /** 使用授权服务器的 JDBC 实现保存授权与同意，注册主键和公开 client_id 刻意不同。 */
    private void authorize(RegisteredClient client, String user) {
        String grant = client.getId() + "-" + user;
        Instant issued = Instant.now();
        OAuth2Authorization authorization = OAuth2Authorization.withRegisteredClient(client)
                .id(grant).principalName(user).authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .accessToken(new OAuth2AccessToken(OAuth2AccessToken.TokenType.BEARER,
                        "fixture-access-" + grant, issued, issued.plusSeconds(60)))
                .refreshToken(new OAuth2RefreshToken("fixture-refresh-" + grant, issued, issued.plusSeconds(120)))
                .build();
        new JdbcOAuth2AuthorizationService(db, clients).save(authorization);
        new JdbcOAuth2AuthorizationConsentService(db, clients)
                .save(OAuth2AuthorizationConsent.withId(client.getId(), user).scope("openid").build());
    }

    private MockHttpServletRequestBuilder request(String id) {
        return post("/internal/clients/delete").contentType(MediaType.APPLICATION_JSON)
                .content("{\"id\":\"" + id + "\"}");
    }

    private void delete(String id, int code) throws Exception {
        mvc.perform(request(id).header("Authorization", "Bearer " + InternalSliceConfig.token()))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(code));
    }

    private void assertGrants(String id, String... users) {
        assertThat(db.queryForList("""
                SELECT principal_name FROM oauth2_authorization_consent WHERE registered_client_id = ?
                """, String.class, id)).containsExactlyInAnyOrder(users);
        assertThat(db.queryForList("""
                SELECT principal_name FROM oauth2_authorization WHERE registered_client_id = ?
                """, String.class, id)).containsExactlyInAnyOrder(users);
    }

    private void assertAudit(String id, String... results) {
        assertThat(db.queryForList("""
                SELECT result FROM platform_audit_log WHERE action = ? AND target_name = ? ORDER BY id
                """, String.class, AuditAction.OAUTH_CLIENT_DELETE, id)).containsExactly(results);
    }

    /** 启用和停用的外部客户端均可删除。相同用户在其他客户端的授权与同意不受影响。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deleteRemovesOnlyTheSelectedClientsGrants(boolean enabled) throws Exception {
        RegisteredClient selected = register("target", enabled, false);
        authorize(selected, "alice");
        authorize(selected, "bob");
        authorize(register("other", true, false), "alice");

        delete("target", EnumResponseType.SUCCESS.getCode());

        assertThat(clients.findById("target")).isNull();
        assertGrants("target");
        assertThat(clients.findById("other")).isNotNull();
        assertGrants("other", "alice");
        assertAudit("target", "SUCCESS");
    }

    /** 未产生授权记录的客户端可正常删除，再次删除仍返回客户端不存在。 */
    @Test
    void deleteWithoutGrantsRetainsMissingClientBehavior() throws Exception {
        register("unused", true, false);
        delete("unused", EnumResponseType.SUCCESS.getCode());
        assertThat(clients.findById("unused")).isNull();
        delete("unused", EnumResponseType.OAUTH2_CLIENT_NOT_EXIST.getCode());
        assertAudit("unused", "SUCCESS", "FAILED");
    }

    /** 逐表制造约束错误，验证三次删除能共同回滚，解除阻断后可重新发起。 */
    @ParameterizedTest
    @ValueSource(strings = {"consent", "authorization", "registration"})
    void failedDeleteRollsBackAndCanBeRetried(String blocked) throws Exception {
        RegisteredClient client = register("target", true, false);
        authorize(client, "alice");
        authorize(client, "bob");
        switch (blocked) {
            case "consent" -> db.update("INSERT INTO keep_consent (client, principal) VALUES (?, ?)", "target", "alice");
            case "authorization" -> db.update("INSERT INTO keep_authorization (id) VALUES (?)", "target-alice");
            case "registration" -> db.update("INSERT INTO keep_registration (id) VALUES (?)", "target");
            default -> throw new IllegalArgumentException(blocked);
        }

        delete("target", EnumResponseType.ERROR.getCode());

        assertThat(clients.findById("target")).isNotNull();
        assertGrants("target", "alice", "bob");
        assertAudit("target", "FAILED");
        releaseConstraints();
        delete("target", EnumResponseType.SUCCESS.getCode());
        assertThat(clients.findById("target")).isNull();
        assertGrants("target");
        assertAudit("target", "FAILED", "SUCCESS");
    }

    /** 内置客户端即使有管理权限也不能删除，原注册、授权和同意均保留。 */
    @Test
    void builtinRemainsProtected() throws Exception {
        authorize(register("builtin", true, true), "alice");
        delete("builtin", EnumResponseType.OAUTH_CLIENT_BUILTIN_LOCKED.getCode());
        assertThat(clients.findById("builtin")).isNotNull();
        assertGrants("builtin", "alice");
        assertAudit("builtin", "FAILED");
    }

    /** 未登录和仅有查看权限的请求均被安全链拦截，不能触发删除或业务成功审计。 */
    @Test
    void deletionRequiresCurrentManagementPermission() throws Exception {
        authorize(register("target", true, false), "alice");
        JwtPermissionResolver resolver = context.getBean(JwtPermissionResolver.class);
        when(resolver.view("viewer", null)).thenReturn(
                new AuthorizationView(List.of("reader"), List.of(InternalSliceConfig.VIEW)));
        String token = InternalSliceConfig.token(InternalSliceConfig.AUDIENCE,
                Map.of("username", "viewer", "permissions", List.of(InternalSliceConfig.MANAGE)));

        mvc.perform(request("target")).andExpect(status().isUnauthorized());
        mvc.perform(request("target").header("Authorization", "Bearer " + token))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value(403));

        assertThat(clients.findById("target")).isNotNull();
        assertGrants("target", "alice");
        assertAudit("target");
    }

    /** 在调用方仍有事务时触发拒绝，外层回滚后 FAILED 审计必须独立保留。 */
    @Test
    void failedAuditCommitsOutsideCallerTransaction() {
        InternalClientController controller = context.getBean(InternalClientController.class);
        TransactionTemplate caller = new TransactionTemplate(context.getBean(DataSourceTransactionManager.class));
        assertThatThrownBy(() -> caller.executeWithoutResult(status -> controller.delete(new IdRequest("missing"))))
                .isInstanceOfSatisfying(CloudPlatformException.class, error ->
                        assertThat(error.getCode()).isEqualTo(EnumResponseType.OAUTH2_CLIENT_NOT_EXIST.getCode()));
        assertAudit("missing", "FAILED");
    }

    /** 审计表拒绝写入时，已提交的客户端删除仍然成功。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void auditFailureDoesNotUndoDeletion(CapturedOutput output) throws Exception {
        authorize(register("audit-fault", true, false), "alice");
        delete("audit-fault", EnumResponseType.SUCCESS.getCode());
        assertThat(clients.findById("audit-fault")).isNull();
        assertGrants("audit-fault");
        assertAudit("audit-fault");
        assertThat(output.getAll()).contains("审计写入失败", AuditAction.OAUTH_CLIENT_DELETE)
                .doesNotContain("fixture-access-", "fixture-refresh-");
    }
}
