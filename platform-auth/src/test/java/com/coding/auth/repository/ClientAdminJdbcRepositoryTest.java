package com.coding.auth.repository;

import com.coding.auth.client.ClientAdminView;
import com.coding.auth.client.ClientType;
import com.coding.auth.client.PlatformClientSettings;
import com.coding.auth.service.ClientAdminService;
import com.coding.auth.service.ClientSecretSealer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWE_SECRET_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWE_SECRET_KID_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWS_SECRET_KEY;
import static com.coding.auth.config.CustomClientSetting.CLIENT_SETTING_JWS_SECRET_KID_KEY;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 用独立的 H2 内存库验证客户端列表的实际 SQL 次数、管理视图、删除范围及失败顺序。 */
class ClientAdminJdbcRepositoryTest {
    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final ClientAdminJdbcRepository repository = new ClientAdminJdbcRepository(db);
    private final JdbcRegisteredClientRepository clients = new JdbcRegisteredClientRepository(db);
    private final ClientAdminService service = new ClientAdminService(clients, repository,
            mock(PasswordEncoder.class), mock(ClientSecretSealer.class));

    @BeforeEach
    void createSchema() {
        String root = "org/springframework/security/oauth2/server/authorization/";
        new ResourceDatabasePopulator(
                new ClassPathResource(root + "client/oauth2-registered-client-schema.sql"),
                new ClassPathResource(root + "oauth2-authorization-schema.sql")).execute(source);
    }

    @AfterEach
    void closeDatabase() {
        source.destroy();
    }

    private static RegisteredClient.Builder client(String id) {
        return RegisteredClient.withId(id).clientId("client-" + id)
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("https://client.example.invalid/callback")
                .scope("openid");
    }

    /** 签发顺序与主键、插入顺序相反。停用的外部客户端保留混合认证方式，内置客户端没有启用标记。 */
    private void registerClients() {
        clients.save(client("a").clientIdIssuedAt(Instant.parse("2026-01-02T00:00:00Z"))
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .clientSecret("test-secret-digest").clientSecretExpiresAt(Instant.parse("2026-02-01T00:00:00Z"))
                .postLogoutRedirectUri("https://client.example.invalid/logout")
                .clientSettings(ClientSettings.builder().setting(PlatformClientSettings.ENABLED_KEY, false)
                        .setting(CLIENT_SETTING_JWS_SECRET_KEY, "test-sealed-jws")
                        .setting(CLIENT_SETTING_JWS_SECRET_KID_KEY, "kid-1")
                        .setting(CLIENT_SETTING_JWE_SECRET_KEY, "test-sealed-jwe")
                        .setting(CLIENT_SETTING_JWE_SECRET_KID_KEY, "kid-2").build())
                .tokenSettings(TokenSettings.builder().accessTokenTimeToLive(Duration.ofMinutes(17)).build())
                .build());
        clients.save(client("b").clientIdIssuedAt(Instant.parse("2026-01-01T00:00:00Z"))
                .authorizationGrantType(new AuthorizationGrantType("urn:coding:grant-type:session-renewal"))
                .clientSettings(ClientSettings.builder().setting(PlatformClientSettings.BUILTIN_KEY, true).build())
                .build());
    }

    /** 写入完成后再启用统计，覆盖从管理服务到两个 JDBC 仓库的全部列表查询。 */
    @ParameterizedTest
    @ValueSource(ints = {0, 1, 10, 100})
    void listExecutesOneQueryRegardlessOfClientCount(int count) {
        for (int i = 0; i < count; i++) {
            clients.save(client("row-" + i).build());
        }
        db.execute("SET QUERY_STATISTICS TRUE");

        assertThat(service.list()).hasSize(count);

        Long queries = db.queryForObject("""
                SELECT COALESCE(SUM(execution_count), 0)
                FROM information_schema.query_statistics
                WHERE UPPER(TRIM(sql_statement)) LIKE 'SELECT%'
                  AND UPPER(sql_statement) LIKE '%OAUTH2_REGISTERED_CLIENT%'
                """, Long.class);
        assertThat(queries).isEqualTo(1L);
    }

    /** 以框架单条查询生成的详情为对照，核对列表的顺序、扩展设置和脱敏结果。 */
    @Test
    void listMatchesDetailsIncludingDisabledClientsWithoutExposingSecrets() {
        registerClients();

        List<ClientAdminView> views = service.list();

        assertThat(views).containsExactly(service.get("b"), service.get("a"));
        assertThat(views.getFirst().isBuiltin()).isTrue();
        assertThat(views.getFirst().isEnabled()).isTrue();
        assertThat(views.getFirst().getType()).isEqualTo(ClientType.PUBLIC);
        ClientAdminView disabled = views.getLast();
        assertThat(disabled.isEnabled()).isFalse();
        assertThat(disabled.getType()).isEqualTo(ClientType.CONFIDENTIAL);
        assertThat(disabled.isHasClientSecret()).isTrue();
        assertThat(disabled.isHasJwsSecret()).isTrue();
        assertThat(disabled.isHasJweSecret()).isTrue();
        assertThat(disabled.getJwsSecretKid()).isEqualTo("kid-1");
        assertThat(disabled.getJweSecretKid()).isEqualTo("kid-2");
        assertThat(JsonMapper.builder().build().writeValueAsString(views))
                .doesNotContain("test-secret-digest", "test-sealed-jws", "test-sealed-jwe");
    }

    /** 第二条记录不可解析时，沿用框架的失败语义，不能只返回已解析的第一条。 */
    @Test
    void malformedSettingsFailTheWholeList() {
        registerClients();
        db.update("UPDATE oauth2_registered_client SET token_settings = ? WHERE id = ?", "{", "a");

        assertThatThrownBy(service::list).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void listsCompleteRegistrationsInIssueTimeOrder() {
        registerClients();
        List<RegisteredClient> registrations = repository.listAll();
        assertThat(registrations).extracting(RegisteredClient::getId).containsExactly("b", "a");
        assertThat(registrations).containsExactly(clients.findById("b"), clients.findById("a"));
    }

    @Test
    void deletesAllConsentsAndAuthorizationsForOnlyTheSelectedClient() {
        registerClients();
        db.execute("""
                CREATE TABLE oauth2_authorization_consent (
                    registered_client_id VARCHAR(100), principal_name VARCHAR(200),
                    PRIMARY KEY (registered_client_id, principal_name)
                )
                """);
        db.update("""
                INSERT INTO oauth2_authorization_consent (registered_client_id, principal_name)
                VALUES ('b', 'user-1'), ('b', 'user-2'), ('a', 'user-1')
                """);
        // 授权记录主键与注册主键分属不同表，刻意让另一个客户端的授权主键和删除目标同名。
        db.update("""
                INSERT INTO oauth2_authorization (id, registered_client_id, principal_name, authorization_grant_type)
                VALUES ('grant-1', 'b', 'user-1', 'authorization_code'),
                       ('grant-2', 'b', 'user-2', 'authorization_code'),
                       ('grant-3', 'b', 'service', 'client_credentials'),
                       ('b', 'a', 'user-1', 'authorization_code')
                """);

        repository.deleteById("b");

        assertThat(repository.listAll()).extracting(RegisteredClient::getId).containsExactly("a");
        assertThat(service.list()).extracting(ClientAdminView::getId).containsExactly("a");
        assertThat(db.queryForList("SELECT registered_client_id FROM oauth2_authorization_consent", String.class))
                .containsExactly("a");
        assertThat(db.queryForList("SELECT id FROM oauth2_authorization", String.class)).containsExactly("b");
    }

    /** 故意不创建授权同意表，使第一条删除失败，验证异常向上传播且未删除客户端。 */
    @Test
    void failedConsentCleanupLeavesRegistrationUntouched() {
        registerClients();
        assertThatThrownBy(() -> repository.deleteById("b")).isInstanceOf(DataAccessException.class);
        assertThat(repository.listAll()).extracting(RegisteredClient::getId).containsExactly("b", "a");
    }
}
