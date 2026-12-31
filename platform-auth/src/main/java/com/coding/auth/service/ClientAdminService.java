package com.coding.auth.service;

import com.coding.auth.client.ClientAdminRequest;
import com.coding.auth.client.ClientAdminView;
import com.coding.auth.client.ClientCreated;
import com.coding.auth.client.ClientSecrets;
import com.coding.auth.client.ClientType;
import com.coding.auth.client.OAuth2Scope;
import com.coding.auth.client.PlatformClientSettings;
import com.coding.auth.client.PlatformScopes;
import com.coding.auth.config.RedisSessionConfig;
import com.coding.auth.repository.ClientAdminJdbcRepository;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.security.oauth2.server.authorization.settings.ClientSettings;
import org.springframework.security.oauth2.server.authorization.settings.TokenSettings;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static com.coding.auth.config.CustomClientSetting.*;
import static com.coding.auth.service.ClientTokenForms.invalid;

/**
 * OAuth 客户端管理（spec §4）。网关将 {@code /api/oauth-clients/**} 转发到 {@code /internal/clients/**}。
 *
 * <p>注入的是原始 JDBC 仓库而不是主仓库：主仓库对停用的客户端返回 null，管理侧要能看到并启用它们。
 */
@Service
public class ClientAdminService {

    private final RegisteredClientRepository repository;
    private final ClientAdminJdbcRepository adminRepository;
    private final PasswordEncoder passwordEncoder;
    private final ExternalClientAssembler assembler;

    /**
     * 管理端直接使用可读取已停用客户端的注册仓库，并为客户端装配器提供凭据处理组件。
     *
     * @param repository 读取和保存完整注册信息的原始 JDBC 仓库
     * @param adminRepository 查询全部注册客户端和删除注册记录的管理仓库
     * @param passwordEncoder 对客户端认证密钥进行编码的密码编码器
     * @param sealer 封存客户端配置中需要还原使用的密钥
     */
    public ClientAdminService(@Qualifier("jdbcRegisteredClientRepository") RegisteredClientRepository repository,
                              ClientAdminJdbcRepository adminRepository, PasswordEncoder passwordEncoder,
                              ClientSecretSealer sealer) {
        this.repository = repository;
        this.adminRepository = adminRepository;
        this.passwordEncoder = passwordEncoder;
        this.assembler = new ExternalClientAssembler(sealer, passwordEncoder);
    }

    /**
     * 按客户端标识签发时间升序返回管理列表。
     *
     * @return 包含停用客户端的管理视图列表
     */
    public List<ClientAdminView> list() {
        // 与详情共用管理视图，只展示密钥是否存在及其版本标识，不返回密钥材料。
        return adminRepository.listAll().stream()
                .map(ClientViews::toView)
                .toList();
    }

    /** 查询 OAuth2 客户端详情。 */
    public ClientAdminView get(String id) {
        // 按注册记录主键加载客户端，管理视图只展示密钥是否存在及其版本标识。
        return ClientViews.toView(load(id));
    }

    /** 列出客户端可选的授权范围。 */
    public List<OAuth2Scope> scopes() {
        return PlatformScopes.CATALOG;
    }

    /** 创建 OAuth2 客户端。 */
    public ClientCreated create(ClientAdminRequest req) {
        if (req.getType() == null) {
            throw invalid("必须选择客户端类型");
        }
        String clientId = StringUtils.hasText(req.getClientId()) ? req.getClientId().trim() : ClientTokenForms.randomClientId();
        if (repository.findByClientId(clientId) != null) {
            throw invalid("client_id 已存在：" + clientId);
        }
        ClientSecrets out = new ClientSecrets();
        // 新建时没有历史配置，组装器按客户端类型补齐默认值，仅收集本次新生成的密钥。
        RegisteredClient client = assembler.assemble(UUID.randomUUID().toString(), clientId, req.getType(), null, req, out);
        repository.save(client);
        return result(client, out);
    }

    /** 内置客户端只改三项；外部客户端 client_id 与类型不可改 */
    public ClientCreated update(ClientAdminRequest req) {
        RegisteredClient existing = load(req.getId());
        if (PlatformClientSettings.isBuiltin(existing)) {
            // 内置客户端只更新受支持的三个字段，不参与外部客户端的认证方式和密钥处理。
            RegisteredClient saved = updateBuiltin(existing, req);
            repository.save(saved);
            return result(saved, new ClientSecrets());
        }
        ClientSecrets out = new ClientSecrets();
        // 标识和类型以库内记录为准，普通编辑不能绕过类型限制或重置原有密钥期限。
        RegisteredClient client = assembler.assemble(existing.getId(), existing.getClientId(),
                ClientViews.typeOf(existing), existing, req, out);
        // 成功保存后才返回本次生成的明文，复用已有密钥时不回传密钥材料。
        repository.save(client);
        return result(client, out);
    }

    /**
     * 在同一事务中删除外部客户端、授权同意及授权记录，任一步失败时一起回滚。
     *
     * @param id 注册记录主键
     * @throws CloudPlatformException 客户端不存在或属于内置客户端
     */
    @Transactional(rollbackFor = Exception.class)
    public void delete(String id) {
        RegisteredClient existing = load(id);
        if (PlatformClientSettings.isBuiltin(existing)) {
            throw new CloudPlatformException(EnumResponseType.OAUTH_CLIENT_BUILTIN_LOCKED);
        }
        adminRepository.deleteById(id);
    }

    /** 更新客户端的启用状态。 */
    public void setEnabled(String id, boolean enabled) {
        RegisteredClient existing = load(id);
        if (!enabled && PlatformClientSettings.isBuiltin(existing)) {
            throw new CloudPlatformException(EnumResponseType.OAUTH_CLIENT_BUILTIN_LOCKED);
        }
        repository.save(RegisteredClient.from(existing)
                .clientSettings(PlatformClientSettings.withEnabled(existing.getClientSettings(), enabled).build())
                .build());
    }

    /**
     * 按客户端现有的认证或令牌配置重置指定类别的密钥。
     *
     * @param id 注册客户端记录的内部标识，对应 {@code RegisteredClient.getId()}
     * @param which 密钥类别，{@code client} 为客户端口令，{@code jws} 为 HMAC 签名密钥，{@code jwe} 为对称加密密钥
     * @return 仅包含本次新生成密钥的凭据对象
     */
    public ClientSecrets resetSecret(String id, String which) {
        RegisteredClient existing = load(id);
        ClientSettings cs = existing.getClientSettings();
        ClientSecrets out = new ClientSecrets();
        RegisteredClient.Builder b = RegisteredClient.from(existing);
        switch (which == null ? "" : which) {
            case "client" -> {
                // 只有当前认证方式使用 client_secret 时才允许重置该凭据。
                if (!ExternalClientAssembler.needsSecret(existing.getClientAuthenticationMethods().stream()
                        .map(ClientAuthenticationMethod::getValue).toList())) {
                    throw invalid("该客户端的认证方式不使用 client_secret");
                }
                out.setClientSecret(ExternalClientAssembler.newClientSecret());
                // 只保存新密钥的编码结果，同时清除原密钥的过期时间。
                b.clientSecret(passwordEncoder.encode(out.getClientSecret())).clientSecretExpiresAt(null);
            }
            case "jws" -> {
                String alg = ExternalClientAssembler.str(cs, CLIENT_SETTING_JWS_SIG_ALG);
                if (!ClientTokenForms.isHmac(alg)) {
                    throw invalid("当前签名算法不使用对称密钥");
                }
                // 根据已配置的 HMAC 算法确定新签名密钥的长度。
                out.setJwsSecret(ClientTokenForms.randomAlnum(ClientTokenForms.jwsSecretBytes(alg)));
                // 封装签名密钥并更新对应的 kid，保留其余客户端设置。
                b.clientSettings(reseal(cs, out.getJwsSecret(), CLIENT_SETTING_JWS_SECRET_KEY, CLIENT_SETTING_JWS_SECRET_KID_KEY));
            }
            case "jwe" -> {
                String keyAlg = ExternalClientAssembler.str(cs, CLIENT_SETTING_JWE_KEY_ALG_KEY);
                // 仅启用了 JWE 且使用对称密钥管理算法的客户端可以重置加密密钥。
                if (!ClientTokenForms.JWE.equals(ExternalClientAssembler.str(cs, CLIENT_SETTING_JWT_TYPE_KEY))
                        || !ClientTokenForms.isSymmetricJwe(keyAlg)) {
                    throw invalid("当前加密方式不使用对称密钥");
                }
                // 读取内容加密算法，供 dir 模式确定密钥长度。
                String enc = ExternalClientAssembler.str(cs, CLIENT_SETTING_JWE_ENC_METHOD_KEY);
                // 缺少内容加密算法时按默认值计算长度，再生成本次返回的明文密钥。
                out.setJweSecret(ClientTokenForms.randomAlnum(ClientTokenForms.jweSecretBytes(keyAlg,
                        enc == null ? ClientTokenForms.DEFAULT_ENC : enc)));
                // 将加密密钥的封装值和新 kid 一起写回，签名密钥保持原值。
                b.clientSettings(reseal(cs, out.getJweSecret(), CLIENT_SETTING_JWE_SECRET_KEY, CLIENT_SETTING_JWE_SECRET_KID_KEY));
            }
            default -> throw invalid("未知的密钥类别 " + which);
        }
        // 保存注册记录后才返回本次生成的明文凭据。
        repository.save(b.build());
        return out;
    }

    /** 未传的地址集合保留原值。登录回调至少留一个，登出回调可传空集合清除。 */
    private RegisteredClient updateBuiltin(RegisteredClient existing, ClientAdminRequest req) {
        RegisteredClient.Builder b = RegisteredClient.from(existing);
        if (req.getRedirectUris() != null) {
            if (req.getRedirectUris().isEmpty()) {
                throw invalid("至少需要一个回调地址");
            }
            b.redirectUris(s -> { s.clear(); s.addAll(req.getRedirectUris()); });
        }
        if (req.getPostLogoutRedirectUris() != null) {
            b.postLogoutRedirectUris(s -> { s.clear(); s.addAll(req.getPostLogoutRedirectUris()); });
        }
        if (req.getAccessTokenTimeToLive() != null) {
            long ttl = req.getAccessTokenTimeToLive();
            //平台前端靠会话续期：token 比会话活得久 → 会话先死、token 成孤儿
            if (ttl < 300 || ttl >= RedisSessionConfig.SESSION_MAX_INACTIVE_SECONDS) {
                throw invalid("内置客户端的 Access Token 有效期需在 300 秒到会话空闲超时（"
                        + RedisSessionConfig.SESSION_MAX_INACTIVE_SECONDS + " 秒）之间");
            }
            b.tokenSettings(TokenSettings.withSettings(existing.getTokenSettings().getSettings())
                    .accessTokenTimeToLive(Duration.ofSeconds(ttl)).build());
        }
        return b.build();
    }

    private ClientSettings reseal(ClientSettings cs, String plain, String secretKey, String kidKey) {
        Map<String, Object> s = new HashMap<>();
        assembler.sealInto(s, plain, secretKey, kidKey);
        return ClientSettings.withSettings(cs.getSettings()).settings(m -> m.putAll(s)).build();
    }

    private RegisteredClient load(String id) {
        RegisteredClient c = StringUtils.hasText(id) ? repository.findById(id) : null;
        if (c == null) {
            throw new CloudPlatformException(EnumResponseType.OAUTH2_CLIENT_NOT_EXIST);
        }
        return c;
    }

    /** 仅返回本次生成的密钥。沿用已有密钥时，管理视图只提供密钥是否存在等信息。 */
    private static ClientCreated result(RegisteredClient client, ClientSecrets out) {
        return new ClientCreated(ClientViews.toView(client), out.isEmpty() ? null : out);
    }
}
