package com.coding.auth.service;

import com.coding.auth.client.ClientAdminRequest;
import com.coding.auth.client.ClientAdminView;
import com.coding.auth.client.ClientCreated;
import com.coding.auth.client.ClientSecrets;
import com.coding.auth.client.ClientType;
import com.coding.auth.client.EnabledOnlyRegisteredClientRepository;
import com.coding.auth.client.PlatformClientSettings;
import com.coding.auth.config.AuthorizationServerConfig;
import com.coding.auth.repository.ClientAdminJdbcRepository;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2ErrorCodes;
import org.springframework.security.oauth2.server.authorization.InMemoryOAuth2AuthorizationService;
import org.springframework.security.oauth2.server.authorization.authentication.ClientSecretAuthenticationProvider;
import org.springframework.security.oauth2.server.authorization.authentication.OAuth2ClientAuthenticationToken;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.OAuth2TokenFormat;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 用 Spring 的注册客户端表和 JDBC 仓库验证保存后再次加载的配置，隔离每个用例的内存库。 */
class ExternalClientUpdateTest {
    private static final String JWK_URL = "https://client.example.invalid/keys";
    private static final String REDIRECT = "https://client.example.invalid/callback";
    private static final String RENEWAL = "urn:coding:grant-type:session-renewal";

    private final SingleConnectionDataSource source = new SingleConnectionDataSource("jdbc:h2:mem:;MODE=MySQL", true);
    private final JdbcTemplate db = new JdbcTemplate(source);
    private final JdbcRegisteredClientRepository repository = new JdbcRegisteredClientRepository(db);
    private final BCryptPasswordEncoder encoder = new BCryptPasswordEncoder(4);
    private final ClientSecretSealer sealer = mock(ClientSecretSealer.class);
    private final ClientAdminService service =
            new ClientAdminService(repository, new ClientAdminJdbcRepository(db), encoder, sealer);

    @BeforeEach
    void setUp() {
        // 与授权服务器使用相同的字段和设置序列化，仅将密钥封装替换为不可复用的测试标识。
        new ResourceDatabasePopulator(new ClassPathResource(
                "org/springframework/security/oauth2/server/authorization/client/oauth2-registered-client-schema.sql"))
                .execute(source);
        when(sealer.seal(anyString())).thenAnswer(call -> UUID.randomUUID().toString());
    }

    @AfterEach
    void closeDatabase() {
        source.destroy();
    }

    /** 普通改名必须同时保留密钥摘要和有效期限，已经过期的记录也不能丢失期限。 */
    @ParameterizedTest
    @ValueSource(longs = {-86400, 86400})
    void editingDoesNotChangeSecretLifetime(long offset) {
        RegisteredClient before = seedLegacyClient(offset);
        ClientAdminRequest change = edit(before.getId());
        change.setClientName("改名");
        change.setClientId("ignored");
        change.setType(ClientType.PUBLIC);

        ClientCreated result = service.update(change);

        RegisteredClient after = repository.findById(before.getId());
        assertThat(after.getClientSecretExpiresAt()).isEqualTo(before.getClientSecretExpiresAt());
        assertThat(after.getClientSecret().equals(before.getClientSecret())).isTrue();
        assertThat(after.getClientIdIssuedAt()).isEqualTo(before.getClientIdIssuedAt());
        assertThat(after.getClientId()).isEqualTo(before.getClientId());
        assertThat(after.getClientName()).isEqualTo("改名");
        assertThat(result.client().getType()).isEqualTo(ClientType.CONFIDENTIAL);
        assertThat(result.client().isEnabled()).isFalse();
        assertThat(result.secrets()).isNull();
    }

    /** 仅显式重置替换旧摘要并移除旧期限，后续更新不能再返回这次的密钥。 */
    @Test
    void resettingSecretStillRemovesLegacyExpiry() {
        RegisteredClient before = seedLegacyClient(-86400);

        ClientSecrets fresh = service.resetSecret(before.getId(), "client");

        RegisteredClient after = repository.findById(before.getId());
        assertThat(after.getClientSecretExpiresAt()).isNull();
        assertThat(encoder.matches(fresh.getClientSecret(), after.getClientSecret())).isTrue();
        assertThat(after.getClientSecret().equals(before.getClientSecret())).isFalse();
        assertThat(service.update(edit(after.getId())).secrets()).isNull();
    }

    /** 在启用状态下走 AUTH 配置的认证提供器，确认改名不会使过期密钥恢复可用。 */
    @Test
    void expiredSecretRemainsRejectedByAuthenticationProviderUntilReset() {
        ClientCreated created = service.create(confidential());
        RegisteredClient saved = repository.findById(created.client().getId());
        // 管理服务使用原始仓库，认证入口只读取已启用的客户端。
        EnabledOnlyRegisteredClientRepository enabled = new EnabledOnlyRegisteredClientRepository(repository);
        ClientSecretAuthenticationProvider provider = new AuthorizationServerConfig()
                .clientSecretAuthenticationProvider(enabled, new InMemoryOAuth2AuthorizationService(), encoder);
        OAuth2ClientAuthenticationToken original = new OAuth2ClientAuthenticationToken(saved.getClientId(),
                ClientAuthenticationMethod.CLIENT_SECRET_BASIC, created.secrets().getClientSecret(), Map.of());
        assertThat(provider.authenticate(original).isAuthenticated()).isTrue();

        repository.save(RegisteredClient.from(saved).clientSecretExpiresAt(Instant.now().minusSeconds(60)).build());
        ClientAdminRequest rename = edit(saved.getId());
        rename.setClientName("仍然启用");
        assertThat(service.update(rename).client().isEnabled()).isTrue();
        assertThatThrownBy(() -> provider.authenticate(original)).isInstanceOfSatisfying(
                OAuth2AuthenticationException.class,
                failure -> assertThat(failure.getError().getErrorCode()).isEqualTo(OAuth2ErrorCodes.INVALID_CLIENT));

        ClientSecrets fresh = service.resetSecret(saved.getId(), "client");
        OAuth2ClientAuthenticationToken replacement = new OAuth2ClientAuthenticationToken(saved.getClientId(),
                ClientAuthenticationMethod.CLIENT_SECRET_BASIC, fresh.getClientSecret(), Map.of());
        assertThat(provider.authenticate(replacement).isAuthenticated()).isTrue();
    }

    /** 表单只提供两种令牌的有效期，不能覆盖已有的授权码、设备码时长或其他未展示的设置。 */
    @Test
    void changingAccessLifetimePreservesAllUnrelatedSettings() {
        RegisteredClient before = seedLegacyClient(86400);
        ClientAdminRequest change = edit(before.getId());
        change.setAccessTokenTimeToLive(7200L);
        service.update(change);

        RegisteredClient after = repository.findById(before.getId());
        TokenSettings tokens = after.getTokenSettings();
        assertThat(tokens.getAccessTokenTimeToLive()).isEqualTo(Duration.ofHours(2));
        assertThat(tokens.getRefreshTokenTimeToLive()).isEqualTo(before.getTokenSettings().getRefreshTokenTimeToLive());
        assertThat(tokens.getAuthorizationCodeTimeToLive()).isEqualTo(Duration.ofSeconds(90));
        assertThat(tokens.getDeviceCodeTimeToLive()).isEqualTo(Duration.ofMinutes(7));
        assertThat(tokens.getAccessTokenFormat()).isEqualTo(OAuth2TokenFormat.REFERENCE);
        assertThat(tokens.isReuseRefreshTokens()).isTrue();
        assertThat(tokens.getSettings()).containsEntry("test.token.option", "keep");
        assertThat(after.getClientSettings().getSettings()).containsEntry("test.client.option", "keep");
        assertThat(after.getClientSettings().isRequireAuthorizationConsent()).isFalse();
        assertThat(after.getClientSettings().isRequireProofKey()).isFalse();
    }

    /** 仅提交名称时，不能因为表单时长使用整数秒而截断库内时长的精度。 */
    @Test
    void omittedLifetimesKeepTheirOriginalDurations() {
        RegisteredClient legacy = seedLegacyClient(86400);
        TokenSettings tokens = TokenSettings.withSettings(legacy.getTokenSettings().getSettings())
                .accessTokenTimeToLive(Duration.ofMinutes(30).plusMillis(500))
                .refreshTokenTimeToLive(Duration.ofDays(2).plusMillis(500)).build();
        repository.save(RegisteredClient.from(legacy).tokenSettings(tokens).build());
        TokenSettings previous = repository.findById(legacy.getId()).getTokenSettings();
        ClientAdminRequest change = edit(legacy.getId());
        change.setClientName("只修改名称");

        service.update(change);

        assertThat(repository.findById(legacy.getId()).getTokenSettings().getSettings())
                .isEqualTo(previous.getSettings());
    }

    /** 显式传入有效期按原范围校验，任一项不合法时其他字段也不写入。 */
    @Test
    void lifetimeBoundariesAreCheckedBeforeSaving() {
        String id = service.create(confidential()).client().getId();
        ClientAdminRequest change = edit(id);
        change.setAccessTokenTimeToLive(60L);
        change.setRefreshTokenTimeToLive(300L);
        assertThat(service.update(change).client().getAccessTokenTimeToLive()).isEqualTo(60L);
        change.setAccessTokenTimeToLive(86400L);
        change.setRefreshTokenTimeToLive(299L);
        assertInvalid(() -> service.update(change));
        assertThat(service.get(id).getAccessTokenTimeToLive()).isEqualTo(60L);
        change.setRefreshTokenTimeToLive(null);
        assertThat(service.update(change).client().getAccessTokenTimeToLive()).isEqualTo(86400L);
        assertThat(service.get(id).getRefreshTokenTimeToLive()).isEqualTo(300L);
    }

    /** 新客户端仍使用平台默认值，后续省略字段时使用已保存的值。 */
    @Test
    void createDefaultsAndOmittedMethodsStayStable() {
        ClientCreated created = service.create(confidential());
        RegisteredClient saved = repository.findById(created.client().getId());
        assertThat(saved.getClientAuthenticationMethods())
                .containsExactly(ClientAuthenticationMethod.CLIENT_SECRET_BASIC);
        assertThat(saved.getClientSecretExpiresAt()).isNull();
        assertThat(saved.getTokenSettings().getAccessTokenFormat()).isEqualTo(OAuth2TokenFormat.SELF_CONTAINED);
        assertThat(saved.getTokenSettings().isReuseRefreshTokens()).isFalse();
        assertThat(saved.getTokenSettings().getAccessTokenTimeToLive()).isEqualTo(Duration.ofHours(1));
        assertThat(saved.getTokenSettings().getRefreshTokenTimeToLive()).isEqualTo(Duration.ofDays(7));
        assertThat(service.update(edit(saved.getId())).secrets()).isNull();

        ClientCreated privateClient = service.create(privateKeyClient());
        ClientCreated unchanged = service.update(edit(privateClient.client().getId()));
        assertThat(unchanged.client().getClientAuthenticationMethods()).containsExactly("private_key_jwt");
        assertThat(unchanged.client().getJweJwkUrl()).isEqualTo(JWK_URL);
        assertThat(unchanged.secrets()).isNull();
    }

    /** 主动删除所有机密认证方式不能自动启用 Basic 或生成新密钥。 */
    @Test
    void rejectsEmptyAuthenticationMethodsOnUpdateBeforeWriting() {
        String id = service.create(privateKeyClient()).client().getId();
        ClientAdminRequest change = edit(id);
        change.setClientAuthenticationMethods(Set.of());

        assertInvalid(() -> service.update(change));

        RegisteredClient saved = repository.findById(id);
        assertThat(saved.getClientAuthenticationMethods()).containsExactly(ClientAuthenticationMethod.PRIVATE_KEY_JWT);
        assertThat(saved.getClientSecret()).isNull();
    }

    /** 创建时也区分未传认证方式和显式传空。 */
    @Test
    void rejectsExplicitlyEmptyAuthenticationMethodsOnCreate() {
        ClientAdminRequest request = confidential();
        request.setClientId("empty-methods");
        request.setClientAuthenticationMethods(Set.of());
        assertInvalid(() -> service.create(request));
        assertThat(repository.findByClientId("empty-methods")).isNull();
    }

    /** 明确从私钥认证改为密钥认证时只生成一次密钥，切换 Basic 和 Post 复用原摘要。 */
    @Test
    void deliberateMethodChangeCreatesOneSecretAndCanClearUnusedJwkUrl() {
        String id = service.create(privateKeyClient()).client().getId();
        ClientAdminRequest change = edit(id);
        change.setClientAuthenticationMethods(Set.of("client_secret_basic"));
        change.setJweJwkUrl("");

        ClientCreated switched = service.update(change);

        RegisteredClient saved = repository.findById(id);
        assertThat(saved.getClientSettings().getJwkSetUrl()).isNull();
        assertThat(encoder.matches(switched.secrets().getClientSecret(), saved.getClientSecret())).isTrue();
        change.setClientAuthenticationMethods(Set.of("client_secret_post"));
        assertThat(service.update(change).secrets()).isNull();
        assertThat(repository.findById(id).getClientSecret().equals(saved.getClientSecret())).isTrue();
    }

    /** 通过请求 DTO 验证 JSON 的 null、空数组和空字符串各自对应的更新语义。 */
    @Test
    void requestBindingPreservesNullAndExplicitClearing() {
        String id = service.create(privateKeyClient()).client().getId();
        JsonMapper mapper = JsonMapper.builder().build();
        ClientAdminRequest retain = mapper.readValue("""
                {"clientAuthenticationMethods":null,"jweJwkUrl":null}
                """, ClientAdminRequest.class);
        retain.setId(id);
        assertThat(service.update(retain).client().getJweJwkUrl()).isEqualTo(JWK_URL);
        ClientAdminRequest removeMethods = mapper.readValue("""
                {"clientAuthenticationMethods":[]}
                """, ClientAdminRequest.class);
        removeMethods.setId(id);
        assertInvalid(() -> service.update(removeMethods));
        ClientAdminRequest clearUrl = mapper.readValue("""
                {"clientAuthenticationMethods":["client_secret_post"],"jweJwkUrl":""}
                """, ClientAdminRequest.class);
        clearUrl.setId(id);
        service.update(clearUrl);
        assertThat(service.get(id).getJweJwkUrl()).isNull();
    }

    /** 私钥认证和非对称 JWE 共用同一地址，任一消费者仍在使用时均不能清空。 */
    @ParameterizedTest
    @ValueSource(strings = {"private_key_jwt", "asymmetric_jwe", "both"})
    void cannotClearJwkUrlWhileStillRequired(String remaining) {
        ClientAdminRequest request = privateKeyClient();
        request.setJwtType("JWE");
        request.setJweKeyAlg("RSA-OAEP-256");
        String id = service.create(request).client().getId();
        ClientAdminRequest change = edit(id);
        change.setJweJwkUrl("   ");
        if ("private_key_jwt".equals(remaining)) {
            change.setJwtType("JWS");
        }
        if ("asymmetric_jwe".equals(remaining)) {
            change.setClientAuthenticationMethods(Set.of("client_secret_post"));
        }

        assertInvalid(() -> service.update(change));

        ClientAdminView after = service.get(id);
        assertThat(after.getJweJwkUrl()).isEqualTo(JWK_URL);
        assertThat(after.getJwtType()).isEqualTo("JWE");
        assertThat(after.isHasClientSecret()).isFalse();
    }

    /** 不再使用公钥时，未传保留，显式空白清除。切出密钥认证时也不能保留旧摘要和过期时间。 */
    @Test
    void optionalJwkUrlCanBeRetainedReplacedAndCleared() {
        RegisteredClient legacy = seedLegacyClient(86400);
        ClientAdminRequest useKey = edit(legacy.getId());
        useKey.setClientAuthenticationMethods(Set.of("private_key_jwt"));
        useKey.setJweJwkUrl(JWK_URL);
        assertThat(service.update(useKey).secrets()).isNull();
        RegisteredClient switched = repository.findById(legacy.getId());
        assertThat(switched.getClientSecret()).isNull();
        assertThat(switched.getClientSecretExpiresAt()).isNull();

        ClientAdminRequest restore = edit(legacy.getId());
        restore.setClientAuthenticationMethods(Set.of("client_secret_post"));
        assertThat(service.update(restore).client().getJweJwkUrl()).isEqualTo(JWK_URL);
        assertThat(repository.findById(legacy.getId()).getClientSecretExpiresAt()).isNull();
        restore.setJweJwkUrl(JWK_URL + "/next");
        assertThat(service.update(restore).client().getJweJwkUrl()).isEqualTo(JWK_URL + "/next");
        restore.setJweJwkUrl("  ");
        assertThat(service.update(restore).client().getJweJwkUrl()).isNull();
        assertThat(service.get(legacy.getId()).getJweJwkUrl()).isNull();
    }

    /** 只启用会话续期时没有 PKCE。后来启用授权码，省略开关应默认开启，显式关闭仍拒绝。 */
    @Test
    void publicClientRequiresPkceWhenAuthorizationCodeIsAddedOrReenabled() {
        ClientAdminRequest request = new ClientAdminRequest();
        request.setType(ClientType.PUBLIC);
        request.setGrantTypes(Set.of(RENEWAL));
        ClientAdminView client = service.create(request).client();
        assertThat(client.isRequireProofKey()).isFalse();
        ClientAdminRequest change = edit(client.getId());
        change.setGrantTypes(Set.of(RENEWAL, "authorization_code"));
        change.setRedirectUris(Set.of(REDIRECT));

        assertThat(service.update(change).client().isRequireProofKey()).isTrue();
        change.setGrantTypes(Set.of(RENEWAL));
        assertThat(service.update(change).client().isRequireProofKey()).isFalse();
        change.setGrantTypes(Set.of("authorization_code"));
        change.setRequireProofKey(false);
        assertInvalid(() -> service.update(change));
        assertThat(service.get(client.getId()).getGrantTypes()).containsExactly(RENEWAL);
        change.setRequireProofKey(true);
        assertThat(service.update(change).client().isRequireProofKey()).isTrue();
    }

    /** 回显历史授权项允许原样保存或显式移除，移除后不再允许按旧记录重新加入。 */
    @Test
    void publicLegacyGrantOnlySurvivesWhileKeptOnTheRecord() {
        String legacy = "legacy_grant";
        RegisteredClient old = RegisteredClient.withId("public-old").clientId("public-old")
                .clientAuthenticationMethod(ClientAuthenticationMethod.NONE)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .authorizationGrantType(new AuthorizationGrantType(legacy))
                .redirectUri(REDIRECT).clientSettings(ClientSettings.builder().requireProofKey(true).build()).build();
        repository.save(old);
        ClientAdminRequest form = edit(old.getId());
        form.setGrantTypes(service.get(old.getId()).getGrantTypes());
        service.update(form);
        assertThat(service.get(old.getId()).getGrantTypes()).containsExactlyInAnyOrder(legacy, "authorization_code");
        form.setGrantTypes(Set.of("authorization_code"));
        service.update(form);
        form.setGrantTypes(Set.of(legacy, "authorization_code"));
        assertInvalid(() -> service.update(form));
    }

    /** 只改名复用两份对称密钥。dir 修改内容加密算法只轮换加密密钥，停用算法后清除相关配置。 */
    @Test
    void tokenFormChangesOnlyRotateAffectedKeysAndDropUnusedSecrets() {
        ClientAdminRequest request = confidential();
        request.setJwtType("JWE");
        request.setJwsSigAlg("HS256");
        request.setJweKeyAlg("dir");
        request.setJweEncMethod("A128GCM");
        ClientCreated created = service.create(request);
        String id = created.client().getId();
        ClientAdminRequest change = edit(id);
        change.setClientName("新名称");

        ClientCreated same = service.update(change);
        assertThat(same.secrets()).isNull();
        assertThat(same.client().getJwsSecretKid()).isEqualTo(created.client().getJwsSecretKid());
        assertThat(same.client().getJweSecretKid()).isEqualTo(created.client().getJweSecretKid());

        change.setJweEncMethod("A256GCM");
        ClientCreated rotated = service.update(change);
        assertThat(rotated.secrets().getClientSecret()).isNull();
        assertThat(rotated.secrets().getJwsSecret()).isNull();
        assertThat(rotated.secrets().getJweSecret()).hasSize(32);
        assertThat(rotated.client().getJweSecretKid()).isNotEqualTo(created.client().getJweSecretKid());
        assertThat(rotated.client().getJwsSecretKid()).isEqualTo(created.client().getJwsSecretKid());

        change.setJwtType("JWS");
        change.setJwsSigAlg("RS256");
        assertThat(service.update(change).secrets()).isNull();
        ClientAdminView finalView = service.get(id);
        assertThat(finalView.isHasJwsSecret()).isFalse();
        assertThat(finalView.isHasJweSecret()).isFalse();
        assertThat(finalView.getJwsSecretKid()).isNull();
        assertThat(finalView.getJweSecretKid()).isNull();
        assertThat(finalView.getJweKeyAlg()).isNull();
        assertThat(finalView.getJweEncMethod()).isNull();
    }

    /** 非 dir 模式下切换内容算法复用原密钥，修改签名算法时仅换签名密钥。 */
    @Test
    void changingSignatureDoesNotRotateKeyWrappingSecret() {
        ClientAdminRequest request = confidential();
        request.setJwtType("JWE");
        request.setJweKeyAlg("A128KW");
        request.setJweEncMethod("A128GCM");
        request.setJwsSigAlg("HS256");
        ClientAdminView before = service.create(request).client();

        ClientAdminRequest change = edit(before.getId());
        change.setJweEncMethod("A256GCM");
        assertThat(service.update(change).secrets()).isNull();
        change.setJwsSigAlg("HS512");
        ClientCreated updated = service.update(change);

        assertThat(updated.secrets().getClientSecret()).isNull();
        assertThat(updated.secrets().getJwsSecret()).hasSize(64);
        assertThat(updated.secrets().getJweSecret()).isNull();
        assertThat(updated.client().getJweSecretKid()).isEqualTo(before.getJweSecretKid());
        assertThat(updated.client().getJwsSecretKid()).isNotEqualTo(before.getJwsSecretKid());
        assertThat(service.update(change).secrets()).isNull();
    }

    /** 带过期期限、非默认时长和扩展设置的历史记录。先回读一次排除数据库时间精度差异。 */
    private RegisteredClient seedLegacyClient(long offset) {
        TokenSettings tokens = TokenSettings.builder().authorizationCodeTimeToLive(Duration.ofSeconds(90))
                .deviceCodeTimeToLive(Duration.ofMinutes(7)).refreshTokenTimeToLive(Duration.ofDays(2))
                .accessTokenFormat(OAuth2TokenFormat.REFERENCE).reuseRefreshTokens(true)
                .setting("test.token.option", "keep").build();
        ClientSettings settings = ClientSettings.builder().requireProofKey(false).requireAuthorizationConsent(false)
                .setting(PlatformClientSettings.ENABLED_KEY, false).setting("test.client.option", "keep").build();
        RegisteredClient legacy = RegisteredClient.withId("legacy").clientId("legacy-id").clientName("历史客户端")
                .clientSecret(encoder.encode(UUID.randomUUID().toString()))
                .clientSecretExpiresAt(Instant.now().plusSeconds(offset))
                .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE).redirectUri(REDIRECT)
                .clientSettings(settings).tokenSettings(tokens).build();
        repository.save(legacy);
        return repository.findById(legacy.getId());
    }

    private static ClientAdminRequest confidential() {
        ClientAdminRequest request = new ClientAdminRequest();
        request.setType(ClientType.CONFIDENTIAL);
        request.setGrantTypes(Set.of("client_credentials"));
        return request;
    }

    private static ClientAdminRequest privateKeyClient() {
        ClientAdminRequest request = confidential();
        request.setClientAuthenticationMethods(Set.of("private_key_jwt"));
        request.setJweJwkUrl(JWK_URL);
        return request;
    }

    private static ClientAdminRequest edit(String id) {
        ClientAdminRequest change = new ClientAdminRequest();
        change.setId(id);
        return change;
    }

    private static void assertInvalid(Runnable action) {
        assertThatThrownBy(action::run).isInstanceOfSatisfying(CloudPlatformException.class,
                failure -> assertThat(failure.getCode()).isEqualTo(EnumResponseType.OAUTH_CLIENT_INVALID.getCode()));
    }
}
