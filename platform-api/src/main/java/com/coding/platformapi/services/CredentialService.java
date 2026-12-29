package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.system.PlatformCredentialMapper;
import com.coding.data.mapper.system.PlatformRegistryProjectMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.system.PlatformCredential;
import com.coding.data.models.system.PlatformRegistryProject;
import com.coding.platformapi.credential.CredentialCipher;
import com.coding.platformapi.credential.CredentialProbeClient;
import com.coding.platformapi.credential.CredentialSecret;
import com.coding.platformapi.credential.ProbeResult;
import com.coding.platformapi.models.CredentialCreateRequest;
import com.coding.platformapi.models.CredentialTestRequest;
import com.coding.platformapi.models.CredentialTestResult;
import com.coding.platformapi.models.CredentialUpdateRequest;
import com.coding.platformapi.models.CredentialView;
import com.coding.platformapi.registry.CredentialRef;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.registry.ProbeSpec;
import com.coding.platformapi.registry.RegistryDialectRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.util.Date;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 凭据库。设计见 docs/development/image-registry.md §9.1。
 *
 * <h3>三条不可动摇的契约</h3>
 * <ol>
 *   <li><b>永不回显</b>：对外只有 {@link CredentialView}，它没有承载凭据内容的字段。
 *       认证字段只以 {@code hasSecret} / {@code fingerprint} 两种派生形态出现。</li>
 *   <li><b>明文只在进程内</b>：只有 {@link #resolveSecret} 返回明文，它是内部消费方
 *       （S3.1 / S3.5）的入口，**不暴露成 HTTP 端点**。</li>
 *   <li><b>测试连接不改变业务状态</b>：它只写 {@code last_verified_*} 两列。</li>
 * </ol>
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CredentialService {

    /**
     * 合法的连接类型。
     *
     * <p><b>本批只放已实现的方言值</b>：{@code REGISTRY} 在 S3.1 里被拆成具体的方言
     * （Harbor / 通用 v2 / Docker Hub），本批只落 {@code HARBOR}。**有意不预放空值** ——
     * 留一个「能选中但没实现」的类型，管理员会建出一条建了也没用的连接，比不做更糟
     * （与 S0.2 拒掉那个恒为空的 scope 列同一判断）。
     *
     * <p>扩展位由 {@code RegistryDialect} 接口 + {@code RegistryDialectRegistry} + 一条护栏测试提供：
     * 加一档 = 加一个枚举值 + 一个实现类 + 一个 UI 选项，其余零改动。
     *
     * <p>⚠️ <b>{@code DOCKERHUB} 的历史（两次翻转，别再翻回去）</b>：
     * 2026-10-14 它从本集合移除（改成平台的**内置档**：没有行、没有 authType、没有密文），
     * 理由是「Docker Hub 在这平台里的角色就是公共镜像的来源，私有镜像该放自建 Harbor」；
     * <b>2026-10-15 用户撤销该裁定</b> —— 私有 Docker Hub 要能配（用户名 + PAT），于是它回到凭据表。
     * 现在两者**并存**：内置档（匿名）只答公共镜像，凭据行只答"我名下"（见 {@code DockerHubDialect}）。
     */
    private static final Set<String> TYPES = Set.of("GIT", "HARBOR", "DOCKERHUB");

    private static final String AUTH_BASIC = "BASIC";

    /** 匿名：没有凭据，出站请求不带 Authorization 头。 */
    static final String AUTH_NONE = "NONE";

    /**
     * GIT 的认证方式。
     *
     * <p>⚠️ GIT <b>不是</b> {@code RegistryDialect}（它不是镜像仓库），所以没法通过接口声明 ——
     * 这是全平台**唯一**一处「类型的认证方式不在 dialect 里」的例外。
     * 再加类型时先问「它是不是一个镜像仓库」，是的话就去实现 dialect。
     */
    private static final Set<String> GIT_AUTH_TYPES = Set.of(AUTH_BASIC, AUTH_NONE);

    private final PlatformCredentialMapper mapper;

    private final CredentialCipher cipher;

    private final CredentialProbeClient probeClient;

    /** 「该类型允许哪种认证方式」要问它 —— 见 {@link #allowedAuthTypes}。 */
    private final RegistryDialectRegistry dialects;

    /** 凭据页展示「归属租户」与流水线连接展示「项目名」用 */
    private final PlatformTenantMapper tenantMapper;

    private final PlatformRegistryProjectMapper projectMapper;

    /** 「平台自己装的那台 Harbor 在哪」—— 写侧要拒掉指向它的手工新建 */
    private final HarborInstallLocator harborInstalls;

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    /** 凭据列表。 */
    public List<CredentialView> list() {
        return list(null, null);
    }

    /**
     * @param type        只要这一类型；null = 全类型
     * @param hatTenantId 请求的租户帽；null = 平台管理员（全量）
     */
    public List<CredentialView> list(String type, String hatTenantId) {
        // 按租户 ID 建立名称索引，供列表批量回填归属信息。
        Map<String, String> names = tenantMapper.listAll().stream()
                .collect(Collectors.toMap(PlatformTenant::getId, PlatformTenant::getName,
                        (a, b) -> a));
        // 按类型和当前身份筛选可见连接，再转换为不含明文的展示对象。
        List<CredentialView> out = mapper.selectAll().stream()
                .filter(c -> type == null || type.equals(c.getType()))
                .filter(c -> visibleTo(c, hatTenantId))
                .map(CredentialService::toView).toList();
        // 从托管项目记录反查凭据所属项目，手工连接没有关联时保持为空。
        Map<String, String> projects = projectByCredential();
        for (CredentialView v : out) {
            v.setTenantName(v.getTenantId() == null ? null : names.get(v.getTenantId()));
            v.setProject(projects.get(v.getId()));
        }
        return out;
    }

    /** 新建凭据。 */
    public CredentialView create(CredentialCreateRequest req) {
        return create(req, null);
    }

    /**
     * @param hatTenantId 请求的租户帽；null = 平台管理员。
     *                    **归属由它决定，请求体里的 tenantId 一律忽略** —— 与
     *                    {@code PipelineRunService} 那次修的是同一个原则：用调用者身份，不用目标租户。
     */
    public CredentialView create(CredentialCreateRequest req, String hatTenantId) {
        // 先检查连接名称、类型和地址，后续按已识别的类型校验认证方式。
        validateCommon(req.getName(), req.getType(), req.getEndpoint());
        // 按连接类型限制认证方式，匿名连接不能同时提交用户名或口令。
        validateAuthOnCreate(req.getType(), req.getAuthType(), req.getUsername(), req.getSecret());
        // 平台 Harbor 的连接由项目同步维护，禁止通过手工表单重复创建。
        assertNotPlatformHarbor(req.getType(), req.getEndpoint());
        if (mapper.selectByName(req.getName()) != null) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NAME_EXIST);
        }

        PlatformCredential c = new PlatformCredential();
        c.setId(ULIDGenerator.generateULID());
        c.setName(req.getName());
        c.setType(req.getType());
        c.setEndpoint(normalizeEndpoint(req.getType(), req.getEndpoint()));
        c.setAuthType(req.getAuthType());
        if (AUTH_NONE.equals(req.getAuthType())) {
            // 匿名：**不写密文**，而不是写一份 username/secret 都是 null 的密文 ——
            // hasSecret 由「secret_encrypted 是否为空」直接得出，不用解密就能判断
            c.setSecretEncrypted(null);
            c.setSecretFingerprint(null);
        } else {
            // 将用户名和口令按同一结构序列化，作为加密和指纹计算的共同输入。
            String json = toJson(new CredentialSecret(req.getUsername(), req.getSecret()));
            // 持久化可用于后续连接的密文，列表视图不返回明文。
            c.setSecretEncrypted(cipher.encrypt(json));
            // 按加密前的内容计算指纹，避免随机加密参数改变同一凭据的标识。
            c.setSecretFingerprint(CredentialCipher.fingerprint(json));
        }
        c.setDescription(req.getDescription());
        c.setEnabled(req.getEnabled() == null || req.getEnabled() ? 1 : 0);
        // **默认关**：逐条显式授权。不传就是不授权。
        c.setUsableByPipelines(req.getUsableByPipelines() != null && req.getUsableByPipelines() ? 1 : 0);
        // 手工建的凭据来源恒为 MANUAL；归属由调用者身份决定（租户自建 → 该租户，管理员 → 平台级）
        c.setSource("MANUAL");
        c.setTenantId(hatTenantId);

        mapper.insert(c);
        return toView(c);
    }

    /**
     * 更新。{@code username} / {@code secret} **留空 = 保持不变**（逐字段）——
     * 这是「永不回显」的必然结果：表单里拿不到旧值，「空」只能解读为「不改」。
     *
     * <p>{@code authType} 变更时**必须重填**：密文是绑 authType 解释的 JSON，跨类型沿用语义会对不上。
     */
    public CredentialView update(CredentialUpdateRequest req) {
        return update(req, null);
    }

    /** 更新凭据。 */
    public CredentialView update(CredentialUpdateRequest req, String hatTenantId) {
        PlatformCredential old = mapper.selectById(req.getId());
        if (old == null) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NOT_EXIST);
        }
        // 先核对原记录的归属和来源，租户不能修改其他租户或平台托管的连接。
        assertTangible(old, hatTenantId);
        // 禁止通过编辑现有连接把目标地址切换到平台 Harbor。
        assertNotPlatformHarbor(req.getType(), req.getEndpoint());
        // 校验修改后的名称、类型和地址，后续按新类型合并认证信息。
        validateCommon(req.getName(), req.getType(), req.getEndpoint());

        // 同名记录可以是当前凭据，只有命中其他记录才拒绝保存。
        PlatformCredential byName = mapper.selectByName(req.getName());
        if (byName != null && !byName.getId().equals(old.getId())) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NAME_EXIST);
        }

        PlatformCredential c = new PlatformCredential();
        c.setId(old.getId());
        c.setName(req.getName());
        c.setType(req.getType());
        c.setEndpoint(normalizeEndpoint(req.getType(), req.getEndpoint()));
        c.setAuthType(req.getAuthType());
        c.setDescription(req.getDescription());
        c.setEnabled(req.getEnabled() == null || req.getEnabled() ? 1 : 0);
        // ⚠️ 授权开关「缺省 = 保持不变」（与下面的 username/secret 同一条约定）：
        // 把"没传"当成"关掉"会让一次只改描述的保存悄悄撤销授权。
        c.setUsableByPipelines(req.getUsableByPipelines() == null
                ? (old.getUsableByPipelines() == null ? 0 : old.getUsableByPipelines())
                : (req.getUsableByPipelines() ? 1 : 0));
        // 归属与来源不随表单变化：手工编辑不得把 Harbor 自动行“改成”平台级手工凭据
        c.setTenantId(old.getTenantId());
        c.setSource(old.getSource());

        // 根据认证方式清除、保留或重建密文和指纹，未填写的字段按原配置合并。
        applyAuth(old, c, req);

        // 将合并后的完整认证结果写回，切换到匿名时需清空原密文。
        mapper.update(c);
        // 只返回连接展示信息，编辑后仍不回显凭据内容。
        return toView(c);
    }

    /** 删除凭据。 */
    public void delete(String id) {
        delete(id, null);
    }

    /** 删除凭据。 */
    public void delete(String id, String hatTenantId) {
        PlatformCredential old = mapper.selectById(id);
        if (old == null) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NOT_EXIST);
        }
        // 删除沿用编辑时的归属与来源检查，托管连接由 Harbor 同步流程维护。
        assertTangible(old, hatTenantId);
        mapper.deleteById(id);
    }

    /**
     * 这行能不能被当前请求改 / 删。
     *
     * <p>两条：{@code source=HARBOR} 的是同步写出来的（换口令走「重建」，不是改表单）；
     * 租户只能动自己租户的行（平台级连接只能在平台视图里碰 —— 无租户帽时，见 {@link #visibleTo}）。
     */
    private static void assertTangible(PlatformCredential c, String hatTenantId) {
        if ("HARBOR".equals(c.getSource())) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "这条连接由 Harbor 组件自动维护，不能手工修改或删除"
                            + "（需要换口令请在镜像仓库页「重建」）");
        }
        if (hatTenantId != null && !hatTenantId.equals(c.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    c.getTenantId() == null
                            ? "平台级连接只能在平台视图下修改或删除"
                            : "这条连接属于别的租户，只能修改或删除自己租户的连接");
        }
    }

    /**
     * 平台 Harbor 不接受手工新建的连接 —— 那是建租户项目时由同步自动发的 robot。
     *
     * <p>不拦的话会多出一条与 robot 长得不一样、{@code credentialMatches} 也认不出来的行，
     * 之后同步会不断地把它当成「已有凭据」而跳过或覆盖。
     */
    private void assertNotPlatformHarbor(String type, String endpoint) {
        if ("HARBOR".equals(type) && harborInstalls.isPlatformHost(endpoint)) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "该地址是平台 Harbor，其连接由同步自动创建，不能手工新建");
        }
    }

    /** 测试连接。 */
    public CredentialTestResult test(CredentialTestRequest req) {
        return test(req, null);
    }

    /**
     * 测试连接。
     *
     * <p>⚠️ <b>必须带归属校验</b>：GIT 分支会把解出来的用户名/口令塞进 Basic 头，
     * 发给**调用者指定的** {@code probeUrl}。租户能看平台级 MANUAL 行（只读），
     * 若不拦，租户成员只要填自己的服务器就能把平台账号的口令原文收走
     * —— 一条 {@code usableByPipelines=0} 的连接也能被这样"用"。
     */
    public CredentialTestResult test(CredentialTestRequest req, String hatTenantId) {
        PlatformCredential c = mapper.selectById(req.getId());
        if (c == null) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NOT_EXIST);
        }
        if (hatTenantId != null && !hatTenantId.equals(c.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "只能测试自己租户的连接");
        }
        if ("HARBOR".equals(c.getSource())) {
            // 平台同步的连接在探测前还要确认对应 Harbor 入口可以使用。
            harborInstalls.requireEndpoint(c.getEndpoint());
        }
        CredentialSecret s = resolveSecret(req.getId());

        ProbeResult result;
        if ("GIT".equals(c.getType())) {
            if (!StringUtils.hasText(req.getProbeUrl())) {
                throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                        "探测 Git 凭据需要给出一个用于测试的仓库地址"
                      + "（凭据是按 host 配的，能不能用取决于具体仓库的权限）");
            }
            // Git 探测使用请求指定的具体仓库，不能只按主机判断访问权限。
            result = probeClient.probeGit(req.getProbeUrl(), s.getUsername(), s.getSecret());
        } else {
            // ⚠️ 走分派表而不是自己判 type —— 手写的「哪些档的探测地址不是 <endpoint>/v2/」清单
            // 就是第二个真相源（S3.1 终审删掉 RegistryService.REGISTRY_TYPES 时反对的那个）
            CredentialRef ref = new CredentialRef(c.getId(), c.getName(), c.getType(),
                    c.getEndpoint(), s.getUsername(), s.getSecret());
            // 由仓库类型确定探测地址、授权头和目标不存在时的提示。
            ProbeSpec spec = dialects.of(c.getType()).probeSpec(ref);
            // 按选定的探测方式请求仓库，将结果转换为可展示的连接状态。
            result = probeClient.probeRegistry(spec.url(), s.getUsername(), s.getSecret(),
                    spec.notFoundMessage(), spec.authorizationHeader());
        }

        // 成功时清除上次错误，失败时只将截断后的提示和校验时间写入台账。
        mapper.updateVerifyResult(c.getId(), result.ok(),
                result.ok() ? null : truncate(result.message()), new Date());
        return new CredentialTestResult(result.ok(), result.message(), result.suggestedUrl());
    }

    /**
     * 取明文凭据 —— **内部消费方（S3.1 / S3.5）的唯一入口，不暴露成 HTTP 端点**。
     *
     * <p><b>本方法不记审计</b>：审计由调用方那一层负责。一次 CI 运行可能取用多次，
     * 记在这里会让一次运行产生 N 条记录。
     */
    public CredentialSecret resolveSecret(String id) {
        PlatformCredential c = mapper.selectById(id);
        if (c == null) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NOT_EXIST);
        }
        return credentialOf(c);
    }

    /** 只解密已核准的这一行，授权和发证之间不再按 ID 重查其他版本的凭据。 */
    private CredentialSecret credentialOf(PlatformCredential c) {
        // ⚠️ 匿名的行没有密文（auth_type=NONE，两列都是 null）—— 返回两个 null 字段而不是抛。
        // 抛的话「测试连接」对**每一条**匿名连接都报「凭据密文为空」，
        // 而不是那句专门为匿名写的「匿名仍可拉取公开仓库」。
        if (!StringUtils.hasText(c.getSecretEncrypted())) {
            return new CredentialSecret(null, null);
        }
        // 解密当前记录中的凭据组合，再按保存时的结构还原账号和口令。
        return fromJson(cipher.decrypt(c.getSecretEncrypted()));
    }

    private void validateCommon(String name, String type, String endpoint) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID, "名称必填");
        }
        if (!TYPES.contains(type)) {
            // 从 TYPES 动态取 —— 写死的话会像 `GIT / REGISTRY` 那样过时，
            // 而那句文案恰好会把管理员引去用**已经被拒**的那个类型。
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "凭据类型仅支持 " + String.join(" / ", TYPES) + "，收到：" + type);
        }
        if (!StringUtils.hasText(endpoint)) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID, "地址必填");
        }
        // authType 的合法性由 requireAllowedAuthType 判（它要知道 type 才问得出允许集合），
        // 这里不再硬编码 BASIC
    }

    /**
     * 地址归一。**问 dialect**（GIT 没有方言，原样 trim）——
     * Docker Hub 那一档会把它统一成 {@code docker.io} 并把别的地址拒掉（见 {@code normalizeEndpoint}）。
     */
    private String normalizeEndpoint(String type, String endpoint) {
        return "GIT".equals(type)
                ? endpoint.trim()
                : dialects.of(type).normalizeEndpoint(endpoint);
    }

    /** 该类型允许的认证方式。**问 dialect，不维护手写清单**。 */
    private Set<String> allowedAuthTypes(String type) {
        if ("GIT".equals(type)) {
            return GIT_AUTH_TYPES;
        }
        // validateCommon 已经拒过未知 type，所以走到这里要么是 GIT，要么是已实现的方言
        return dialects.of(type).authTypes();
    }

    private void requireAllowedAuthType(String type, String authType) {
        Set<String> allowed = allowedAuthTypes(type);
        if (authType == null || !allowed.contains(authType)) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "该类型支持的认证方式为 " + String.join(" / ", allowed) + "，收到：" + authType);
        }
    }

    private void validateAuthOnCreate(String type, String authType, String username, String secret) {
        requireAllowedAuthType(type, authType);
        if (AUTH_NONE.equals(authType)) {
            if (StringUtils.hasText(username) || StringUtils.hasText(secret)) {
                throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                        "认证方式为匿名时不能填写用户名与密码");
            }
            return;
        }
        if (!StringUtils.hasText(username) || !StringUtils.hasText(secret)) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "认证方式为用户名密码时，用户名与密码/令牌都必须填写");
        }
    }

    /**
     * 更新时的认证处理：**先合并出最终的用户名/密码，再校验合并结果**（而不是校验请求里的原始值）。
     *
     * <p>这样「只改了用户名、密码留空沿用旧的」与「从匿名改成 BASIC 必须重填」是同一条判据，
     * 不会各写一套 —— S0.2 原来那条独立的「authType 变更必须重填」规则被它完整吸收
     * （BASIC / NONE 之间只有两种切换，两种都在下面处理了）。
     *
     * <p>⚠️ 改成 {@code NONE} **即清空凭据** —— S0.2 原来的「留空 = 保持不变」是「永不回显」的
     * 必然结果，但它同时意味着**凭据一旦填了就再也清不掉**：表单里拿不到旧值，"空"只能读作"不改"。
     * 这条死路在本批被 {@code NONE} 打开（删了重建不再是唯一出路）。
     */
    private void applyAuth(PlatformCredential old, PlatformCredential target, CredentialUpdateRequest req) {
        requireAllowedAuthType(req.getType(), req.getAuthType());

        if (AUTH_NONE.equals(req.getAuthType())) {
            if (StringUtils.hasText(req.getUsername()) || StringUtils.hasText(req.getSecret())) {
                throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                        "认证方式为匿名时不能填写用户名与密码");
            }
            target.setSecretEncrypted(null);
            target.setSecretFingerprint(null);
            return;
        }

        // 逐字段合并：哪个字段空就沿用旧值（旧值要解密一次才拿得到）
        boolean oldHadBasic = AUTH_BASIC.equals(old.getAuthType())
                && StringUtils.hasText(old.getSecretEncrypted());
        // 只有原认证方式为 Basic 且仍有密文时，才允许从原凭据补齐未填写的字段。
        CredentialSecret current = oldHadBasic
                ? fromJson(cipher.decrypt(old.getSecretEncrypted()))
                : new CredentialSecret(null, null);
        String username = StringUtils.hasText(req.getUsername()) ? req.getUsername() : current.getUsername();
        String secret = StringUtils.hasText(req.getSecret()) ? req.getSecret() : current.getSecret();
        if (!StringUtils.hasText(username) || !StringUtils.hasText(secret)) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "认证方式为用户名密码时，用户名与密码/令牌都必须填写"
                  + (oldHadBasic ? "" : "（从匿名改过来时必须重填）"));
        }
        // 合并结果与旧值逐字段相同 → **原样沿用旧密文**，不重新加密。
        // AESUtils 每次调用用随机 salt + IV，重加密会让密文字节变化 ——
        // 而 S0.2 的契约是「留空 = 保持不变」：「只改了描述」不该顺带把凭据重写一遍。
        if (oldHadBasic
                && Objects.equals(username, current.getUsername())
                && Objects.equals(secret, current.getSecret())) {
            target.setSecretEncrypted(old.getSecretEncrypted());
            target.setSecretFingerprint(old.getSecretFingerprint());
            return;
        }
        // 仅在合并结果发生变化时，才重新序列化完整的账号和口令。
        String json = toJson(new CredentialSecret(username, secret));
        // 加密合并后的凭据，避免把表单省略的字段误写为空。
        target.setSecretEncrypted(cipher.encrypt(json));
        // 指纹与新密文使用同一份合并结果，避免变更后继续沿用旧指纹。
        target.setSecretFingerprint(CredentialCipher.fingerprint(json));
    }

    private String toJson(CredentialSecret s) {
        return jsonMapper.writeValueAsString(s);
    }

    private CredentialSecret fromJson(String json) {
        try {
            return jsonMapper.readValue(json, CredentialSecret.class);
        } catch (Exception e) {
            // 解密成功但 JSON 解析失败 = 密文或主密钥不对；不降级、不返回半个对象
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_CIPHERTEXT_INVALID,
                    "凭据内容无法解析（密文损坏或主密钥与写入时不一致）");
        }
    }

    private static String truncate(String s) {
        if (s == null) {
            return null;
        }
        return s.length() <= 255 ? s : s.substring(0, 255);
    }

    /** 实体 → 视图。**这里就是「永不回显」的落点**：密文与用户名都不进视图。 */
    private static CredentialView toView(PlatformCredential c) {
        CredentialView v = new CredentialView();
        v.setId(c.getId());
        v.setName(c.getName());
        v.setType(c.getType());
        v.setEndpoint(c.getEndpoint());
        v.setHost(HarborInstallLocator.hostOf(c.getEndpoint()));
        v.setAuthType(c.getAuthType());
        v.setHasSecret(StringUtils.hasText(c.getSecretEncrypted()));
        v.setFingerprint(c.getSecretFingerprint());
        v.setDescription(c.getDescription());
        v.setEnabled(c.getEnabled() != null && c.getEnabled() == 1);
        v.setUsableByPipelines(c.getUsableByPipelines() == null ? 0 : c.getUsableByPipelines());
        v.setLastVerifiedAt(c.getLastVerifiedAt());
        v.setLastVerifyError(c.getLastVerifyError());
        v.setTenantId(c.getTenantId());
        v.setSource(c.getSource());
        v.setCreatedAt(c.getCreatedAt());
        v.setUpdatedAt(c.getUpdatedAt());
        return v;
    }

    /**
     * Harbor 组件托管的镜像仓库凭据（source=HARBOR）：按 name 存在则覆盖密文与地址，
     * 否则新建。只被 {@code HarborRegistryService} 调用。
     *
     * <p>{@code tenantId} 为 null = 平台共享（`platform` 项目）。调用方负责保证
     * name/endpoint/robot 名来自 Harbor 的真实响应。
     *
     * @return 凭据 id
     */
    public String upsertManagedRegistry(String name, String endpoint, String tenantId,
                                        String username, String secret, String description) {
        PlatformCredential existing = mapper.selectByName(name);
        PlatformCredential c = existing != null ? existing : new PlatformCredential();
        if (existing == null) {
            c.setId(ULIDGenerator.generateULID());
            c.setName(name);
        }
        c.setType("HARBOR");
        c.setEndpoint(normalizeEndpoint("HARBOR", endpoint));
        c.setAuthType(AUTH_BASIC);
        // 将本次同步取得的机器人账号和口令作为一组保存。
        String json = toJson(new CredentialSecret(username, secret));
        // 托管连接始终使用本次机器人凭据生成的密文。
        c.setSecretEncrypted(cipher.encrypt(json));
        // 用同一份机器人凭据刷新指纹，保持与手工连接相同的计算口径。
        c.setSecretFingerprint(CredentialCipher.fingerprint(json));
        c.setDescription(description);
        c.setEnabled(1);
        c.setUsableByPipelines(1);
        c.setTenantId(tenantId);
        c.setSource("HARBOR");
        if (existing == null) {
            mapper.insert(c);
        } else {
            mapper.update(c);
        }
        return c.getId();
    }

    // ---- 流水线里的逐条授权----

    /**
     * 可以给流水的 git / 推送节点引用的连接。只回展示和门禁字段，
     * 与 S3.1 的 {@code /registry/connections} 同一形状：租户进不去凭据页
     * （那个端点要 {@code platform:credential:read}），所以不能复用 {@code /credential/list}。
     */
    public List<ConnectionView> pipelineUsableConnections(String type) {
        return pipelineUsableConnections(type, null);
    }

    /**
     * @param hatTenantId 请求的租户帽；null = 平台管理员（看全量）。
     *                    租户只看自己租户的（规则见 {@link #visibleTo}）。
     */
    public List<ConnectionView> pipelineUsableConnections(String type, String hatTenantId) {
        Map<String, String> projectByCredential = projectByCredential();
        return mapper.selectAll().stream()
                .filter(c -> type.equals(c.getType()))
                .filter(c -> c.getUsableByPipelines() != null && c.getUsableByPipelines() == 1)
                .filter(c -> c.getEnabled() != null && c.getEnabled() == 1)
                .filter(c -> visibleTo(c, hatTenantId))
                .sorted(Comparator.comparing(PlatformCredential::getName,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(c -> new ConnectionView(c.getId(), c.getName(), c.getEndpoint(),
                        projectByCredential.get(c.getId())))
                .toList();
    }

    /**
     * 凭据对当前请求是否可见：**管理员看全量，租户只看自己租户的**。
     *
     * <p>⚠️ 这里曾有一条「平台级手工建的凭据对所有租户只读可见」的规则（当时的"公共读"），
     * 2026-10-30 去掉：它没有开关，等于"平台级 = 公开"，于是管理员建的私有 Docker Hub /
     * 外部 Harbor 会漏进每个租户的镜像仓库页。
     * 现在平台级只剩**内置的 Docker Hub**（{@code BuiltinRegistry}，不是凭据行）对所有人可见。
     */
    static boolean visibleTo(PlatformCredential c, String hatTenantId) {
        if (hatTenantId == null) {
            return true;
        }
        return hatTenantId.equals(c.getTenantId());
    }

    /** 凭据 id → 镜像项目名（流水线下拉展示用；量小，一次全取） */
    private Map<String, String> projectByCredential() {
        return projectMapper.selectAll().stream()
                .filter(p -> p.getCredentialId() != null)
                .collect(Collectors.toMap(PlatformRegistryProject::getCredentialId,
                        PlatformRegistryProject::getProjectName, (a, b) -> a));
    }

    /**
     * 引用一条连接前必须过这里。**明确拒绝，绝不静默降级成"匿名去拉"** ——
     * 静默降级会让租户以为用的是自己的凭据，实际却是平台匿名出站。
     *
     * @param expectedType 这个节点要的是 GIT 还是 registry 连接；类型不符也算未授权。
     *                     **传 null = 不校验类型**（镜像节点只要求「是一条被授权的 registry 连接」，
     *                     它不关心对方是 Harbor 还是别的方言）
     */
    public void assertUsableByPipelines(String id, String expectedType) {
        assertUsableByPipelines(id, expectedType, null);
    }

    /** 带租户帽的版本：别家的凭据、平台共享的 HARBOR 凭据一律拒（见 {@link #visibleTo}） */
    public void assertUsableByPipelines(String id, String expectedType, String hatTenantId) {
        requirePipelineCredential(id, expectedType, hatTenantId);
    }

    /** 校验授权后返回同一条凭据，供预览和真实运行分别读取。 */
    private PlatformCredential requirePipelineCredential(String id, String expectedType, String hatTenantId) {
        PlatformCredential c = id == null ? null : mapper.selectById(id);
        if (c == null) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_NOT_EXIST,
                    "连接不存在，未授权在流水线里使用：" + id);
        }
        if (expectedType != null && !expectedType.equals(c.getType())) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "连接类型不符（需要 " + expectedType + "，实际 " + c.getType() + "），未授权在流水线里使用");
        }
        if (c.getUsableByPipelines() == null || c.getUsableByPipelines() != 1) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "该连接未授权在流水线里使用：" + c.getName()
                            + "（凭据上没有开「允许流水线使用」）");
        }
        if (!visibleTo(c, hatTenantId)) {
            // 两种拒因给不同的话：平台级连接是最常见的撞墙方式
            // （在平台视图下配的，戴上任一个租户的帽子就引用不到 —— 管理员也一样，判据是帽子不是角色）
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID,
                    "该连接未授权在流水线里使用：" + c.getName()
                            + (c.getTenantId() == null
                                    ? "（平台级连接只能在平台视图里使用；租户请用自己租户的连接）"
                                    : "（这条连接属于别的租户）"));
        }
        return c;
    }

    /**
     * 可在流水线的**镜像节点**里引用的连接 —— 即除 git 之外的那些（Harbor / Docker Hub…）。
     *
     * <p>与 git 那条同一形状、同一 code：都是「列出可在流水线里使用的连接」，只是面向的节点不同。
     */
    public List<ConnectionView> pipelineUsableRegistryConnections() {
        return pipelineUsableRegistryConnections(null);
    }

    /** 筛选流水线可用的镜像仓库连接。 */
    public List<ConnectionView> pipelineUsableRegistryConnections(String hatTenantId) {
        Map<String, String> projectByCredential = projectByCredential();
        Map<String, HarborInstallLocator.Gate> gates = new HashMap<>();
        return mapper.selectAll().stream()
                .filter(c -> !"GIT".equals(c.getType()))
                .filter(c -> c.getUsableByPipelines() != null && c.getUsableByPipelines() == 1)
                .filter(c -> c.getEnabled() != null && c.getEnabled() == 1)
                .filter(c -> visibleTo(c, hatTenantId))
                .sorted(Comparator.comparing(PlatformCredential::getName,
                        Comparator.nullsLast(Comparator.naturalOrder())))
                .map(c -> {
                    HarborInstallLocator.Gate gate = pipelineRegistryGate(c, gates);
                    return new ConnectionView(c.getId(), c.getName(), c.getEndpoint(),
                            projectByCredential.get(c.getId()), gate.issue(), gate.warning());
                })
                .toList();
    }

    /** 同一地址的机器人复用本次查询的探测结果。手工凭据不受托管 Harbor 状态影响。 */
    private HarborInstallLocator.Gate pipelineRegistryGate(
            PlatformCredential credential, Map<String, HarborInstallLocator.Gate> gates) {
        if (!"HARBOR".equals(credential.getSource())) {
            return HarborInstallLocator.Gate.CLEAR;
        }
        String endpoint = credential.getEndpoint();
        String key = HarborInstallLocator.canonicalHost(endpoint).toLowerCase(Locale.ROOT);
        return gates.computeIfAbsent(key, ignored -> {
            try {
                return harborInstalls.endpointGate(endpoint, true);
            } catch (RuntimeException e) {
                log.warn("无法探测流水线托管 Harbor 状态", FailureDiagnostics.diagnostic(e));
                return new HarborInstallLocator.Gate("无法确认平台 Harbor 状态，请重新探测", null);
            }
        });
    }

    /**
     * 只校授权 + 取 endpoint，**不解密** —— 给「预览 / 保存校验」那条路径用。
     *
     * <p>为什么要有它：带镜像节点的画布**离开连接就渲染不出来**（目标镜像地址 = 连接 endpoint +
     * 仓库路径 + tag），所以预览与保存也得把连接交给渲染器；但那条路径产出的东西**会给用户看**
     * （预览页原样显示 YAML），所以「预览路径不给凭据」这条边界收窄成「**不给凭据内容**」——
     * 这里返回的 ref 两个凭据字段都是 null，渲染只用得到 endpoint。
     */
    public PipelineConnectionRef endpointOnlyRef(String id,
                                                                                  String expectedType) {
        return endpointOnlyRef(id, expectedType, null);
    }

    /** 核实流水线的凭据使用权限后提取端点引用。 */
    public PipelineConnectionRef endpointOnlyRef(String id,
                                                                                  String expectedType,
                                                                                  String hatTenantId) {
        PlatformCredential c = requirePipelineCredential(id, expectedType, hatTenantId);
        return new PipelineConnectionRef(
                c.getId(), c.getEndpoint(), null, null, projectOf(c.getId()), AUTH_NONE.equals(c.getAuthType()));
    }

    /** 在流水线访问范围内解析凭据引用。 */
    public PipelineConnectionRef resolveForPipeline(String id,
                                                                                       String expectedType) {
        return resolveForPipeline(id, expectedType, null);
    }

    /** 在流水线访问范围内解析凭据引用。 */
    public PipelineConnectionRef resolveForPipeline(String id,
                                                                                       String expectedType,
                                                                                       String hatTenantId) {
        PlatformCredential c = requirePipelineCredential(id, expectedType, hatTenantId);
        // 解析流水线凭据时，先核对平台 Harbor 的端点状态，再读取用户名和密钥。
        if ("HARBOR".equals(c.getSource())) {
            harborInstalls.requireEndpoint(c.getEndpoint());
        }
        // 只有显式 NONE 才可匿名访问。预览不解密，运行和源码读取遇到残缺密文则拒绝。
        if (AUTH_NONE.equals(c.getAuthType())) {
            return new PipelineConnectionRef(c.getId(), c.getEndpoint(), null, null, projectOf(c.getId()), true);
        }
        CredentialSecret secret = credentialOf(c);
        if (secret == null || !StringUtils.hasText(secret.getUsername()) || !StringUtils.hasText(secret.getSecret())) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_INVALID, "连接凭据不完整，请重新配置");
        }
        return new PipelineConnectionRef(c.getId(), c.getEndpoint(), secret.getUsername(), secret.getSecret(),
                projectOf(c.getId()));
    }

    /**
     * 凭据 → 它所属的 Harbor 项目（镜像项目台账）。没有就 null。
     * <p>渲染方要用它补镜像地址里的项目段 —— 平台建的 Harbor 凭据是**项目级** robot，
     * 那个项目名是平台自己起的，不该让用户再抄一遍。
     */
    private String projectOf(String credentialId) {
        return credentialId == null ? null : projectByCredential().get(credentialId);
    }

    /**
     * 窄投影：身份、地址与镜像项目名（Harbor 自动凭据才有），**没有认证方式的任何痕迹**。
     * 老调用/测试用 3 参构造（project 为 null）。
     *
     * @param id 连接标识
     * @param name 连接名称
     * @param endpoint 服务地址
     * @param project 仓库项目
     * @param componentIssue 组件异常信息
     * @param componentWarning 组件警告信息
     */
    @Schema(description = "连接的地址、仓库项目及组件状态信息")
    public record ConnectionView(
            @Schema(description = "连接标识") String id,
            @Schema(description = "连接名称") String name,
            @Schema(description = "服务地址") String endpoint,
            @Schema(description = "仓库项目") String project,
            @Schema(description = "组件异常信息") String componentIssue,
            @Schema(description = "组件警告信息") String componentWarning) {
        /**
         * 构建带仓库项目的连接视图，不附带组件阻断原因或降级提醒。
         *
         * @param id 连接标识
         * @param name 连接展示名
         * @param endpoint 服务地址
         * @param project 仓库项目名称
         */
        public ConnectionView(String id, String name, String endpoint, String project) {
            this(id, name, endpoint, project, null, null);
        }

        /**
         * 仅返回连接标识、名称和地址，仓库项目及组件状态字段留空。
         *
         * @param id 连接标识
         * @param name 连接展示名
         * @param endpoint 服务地址
         */
        public ConnectionView(String id, String name, String endpoint) {
            this(id, name, endpoint, null);
        }
    }
}
