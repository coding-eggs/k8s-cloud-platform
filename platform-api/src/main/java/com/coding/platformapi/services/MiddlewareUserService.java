package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareUserCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCredentialDTO;
import com.coding.common.models.middleware.MiddlewareUserDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserListRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserPasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserRules;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.k8s.K8sMiddlewareClient;
import org.springframework.stereotype.Service;
import tools.jackson.databind.json.JsonMapper;

import java.security.SecureRandom;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户管理的平台侧：归属校验、口令生成、一次性返回。
 *
 * <p>执行下沉到 k8s-server（按 code 分派到各家适配器）；这里只管"能不能操作"和"口令从哪来"。
 * 明文口令只在 {@link #create} / {@link #changePassword} 的返回值里出现一次，
 * 不进日志、不进审计、不落台账。
 */
@Service
public class MiddlewareUserService {

    /** 能做用户管理的中间件（Redis 只支持改口令，另在方法内判断） */
    public static final Set<String> SUPPORTED_CODES = MiddlewareUserRules.SUPPORTED_CODES;

    /** 需要"实例已开启鉴权"才有账号概念的中间件 */
    private static final Set<String> NEEDS_AUTH = Set.of("milvus", "nacos");

    /** 各家的内置账号名：不允许新建、不允许删除 */
    private static final Map<String, Set<String>> RESERVED = Map.of(
            "mysql", Set.of("root"),
            "milvus", Set.of("root"),
            "elasticsearch", Set.of("elastic"),
            "redis", Set.of("default"),
            // bitnami cluster operator 的默认用户；它同时是平台调 management API 的凭据，
            // 被改名/删掉 = 平台再也管不了这个实例
            "rabbitmq", Set.of("user"));

    private static final SecureRandom RANDOM = new SecureRandom();

    private final PlatformMiddlewareInstanceMapper instances;
    private final MiddlewareOwnership ownership;
    private final K8sMiddlewareClient client;
    private final JsonMapper jsonMapper;

    public MiddlewareUserService(PlatformMiddlewareInstanceMapper instances, K8sMiddlewareClient client,
                                 JsonMapper jsonMapper, MiddlewareOwnership ownership) {
        this.ownership = ownership;
        this.instances = instances;
        this.client = client;
        this.jsonMapper = jsonMapper;
    }

    /** 检查中间件用户名的格式。 */
    public static boolean validUsername(String username) {
        return MiddlewareUserRules.validUsername(username);
    }

    /** 检查中间件口令长度限制。 */
    public static void requirePasswordLength(String password) {
        MiddlewareUserRules.requirePasswordLength(password);
    }

    /**
     * 列出中间件实例的用户。
     *
     * @param req 指定要列出账号的中间件实例
     * @param tenantId 租户标识
     */
    public List<MiddlewareUserView> list(MiddlewareUserListRequestDTO req, String tenantId) {
        // 先核对实例和当前命名空间分配，禁止仅凭实例 ID 查询账号。
        PlatformMiddlewareInstance instance = require(req.getInstanceId(), tenantId);
        // 只有已接入用户管理的产品才允许列出账号。
        requireSupported(instance);
        // Milvus 和 Nacos 还要求实例在创建时已启用鉴权。
        requireAuthIfNeeded(instance);
        // 从核验过的实例生成查询参数，按产品编码选择执行面的账号入口。
        return client.listUsers(instance.getCode(), listDto(instance));
    }

    /**
     * 查询实例支持的角色。
     *
     * @param instanceId 用于确定产品及可选角色的中间件实例标识
     * @param tenantId 租户标识
     */
    public List<String> roles(String instanceId, String tenantId) {
        // 依据当前租户和分配关系确认实例可见性。
        PlatformMiddlewareInstance instance = require(instanceId, tenantId);
        // 角色候选按产品能力判断，此处不额外检查实例鉴权开关。
        requireSupported(instance);
        // 使用台账记录的集群、命名空间和实例名查询该产品的可用角色。
        return client.userRoles(instance.getCode(), listDto(instance));
    }

    /**
     * 为目标中间件实例创建用户。
     *
     * @param req 目标实例、用户名、角色和口令，口令为空白时自动生成
     * @param tenantId 租户标识
     */
    public MiddlewareUserCredentialDTO create(MiddlewareUserCreateRequestDTO req, String tenantId) {
        // 按租户和空间分配核实账号要创建在哪个实例上。
        PlatformMiddlewareInstance instance = require(req.getInstanceId(), tenantId);
        // 核对产品支持新增用户，并排除只允许改密的 Redis。
        requireCreatable(instance);
        // 先执行各产品共用的用户名格式校验。
        MiddlewareUserRules.requireUsername(req.getUsername());
        // 再按产品保留名单排除内置账号，避免覆盖实例管理身份。
        requireNotReserved(instance.getCode(), req.getUsername());

        // 未指定初始口令时由平台生成，显式填写时去掉首尾空白。
        String password = isBlank(req.getPassword()) ? randomPassword() : req.getPassword().trim();
        // 对最终下发的口令统一执行长度检查。
        MiddlewareUserRules.requirePasswordLength(password);

        MiddlewareUserCreateRequestDTO dto = new MiddlewareUserCreateRequestDTO();
        dto.setInstanceId(instance.getId());
        dto.setClusterId(instance.getClusterId());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setUsername(req.getUsername());
        dto.setPassword(password);
        dto.setRole(req.getRole());
        dto.setTenantId(tenantId);
        // 目标位置和产品编码取自已校验的实例，账号和角色使用本次请求值。
        return client.createUser(instance.getCode(), dto);
    }

    /**
     * 变更中间件用户口令。
     *
     * @param req 目标实例、用户名及新口令，新口令为空白时自动生成
     * @param tenantId 租户标识
     */
    public MiddlewareUserCredentialDTO changePassword(MiddlewareUserPasswordRequestDTO req, String tenantId) {
        // 修改口令前重新核对目标实例的租户与空间分配。
        PlatformMiddlewareInstance instance = require(req.getInstanceId(), tenantId);
        // 改密仅检查用户管理能力，Redis 也可进入此流程。
        requireSupported(instance);
        // 对需显式启用鉴权的产品，先核对实例保存的鉴权开关。
        requireAuthIfNeeded(instance);
        // 改密检查用户名格式，创建和删除流程的内置账号限制不在此处应用。
        MiddlewareUserRules.requireUsername(req.getUsername());

        // 新口令留空时生成替代值，后续校验和执行使用同一份结果。
        String password = isBlank(req.getNewPassword()) ? randomPassword() : req.getNewPassword().trim();
        // 按实际下发值检查长度，生成的口令也走相同规则。
        MiddlewareUserRules.requirePasswordLength(password);

        MiddlewareUserPasswordRequestDTO dto = new MiddlewareUserPasswordRequestDTO();
        dto.setInstanceId(instance.getId());
        dto.setClusterId(instance.getClusterId());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setUsername(req.getUsername());
        dto.setNewPassword(password);
        dto.setTenantId(tenantId);
        // 用实例的产品编码和台账位置发送改密请求，返回执行面确认的结果。
        return client.changeUserPassword(instance.getCode(), dto);
    }

    /**
     * 删除中间件实例中的指定用户。
     *
     * @param req 待删除账号所在的实例标识及用户名
     * @param tenantId 租户标识
     */
    public void drop(MiddlewareUserDeleteRequestDTO req, String tenantId) {
        // 删除账号前核对目标实例仍属于调用者可访问的空间分配。
        PlatformMiddlewareInstance instance = require(req.getInstanceId(), tenantId);
        // 先检查产品是否允许删除用户，Redis 只支持改密。
        requireDeletable(instance);
        // 按产品保护内置账号，避免删除实例管理所需的身份。
        requireNotReserved(instance.getCode(), req.getUsername());

        MiddlewareUserDeleteRequestDTO dto = new MiddlewareUserDeleteRequestDTO();
        dto.setInstanceId(instance.getId());
        dto.setClusterId(instance.getClusterId());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setUsername(req.getUsername());
        dto.setTenantId(tenantId);
        // 仅向已核实的实例发送指定用户名的删除请求。
        client.deleteUser(instance.getCode(), dto);
    }

    // ---------- 内部 ----------

    private PlatformMiddlewareInstance require(String instanceId, String tenantId) {
        if (isBlank(instanceId)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少实例 id");
        }
        PlatformMiddlewareInstance instance = instances.selectByPrimaryKey(instanceId);
        if (instance == null || instance.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "实例不存在");
        }
        if (tenantId != null && !tenantId.equals(instance.getTenantId())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无权操作该实例");
        }
        // 实例记录上的租户匹配后，还需排除命名空间已重新分配的情况。
        ownership.check(instance);
        return instance;
    }

    private void requireSupported(PlatformMiddlewareInstance instance) {
        if (!SUPPORTED_CODES.contains(instance.getCode())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该中间件暂不支持用户管理");
        }
    }

    private void requireCreatable(PlatformMiddlewareInstance instance) {
        String code = instance.getCode();
        requireSupported(instance);
        if ("redis".equals(code)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Redis 不支持新增用户（opstree 不管理 ACL 用户），只支持修改口令");
        }
        requireAuthIfNeeded(instance);
    }

    private void requireDeletable(PlatformMiddlewareInstance instance) {
        String code = instance.getCode();
        requireSupported(instance);
        if ("redis".equals(code)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Redis 不支持删除用户，只支持修改口令");
        }
        requireAuthIfNeeded(instance);
    }

    private void requireAuthIfNeeded(PlatformMiddlewareInstance instance) {
        if (!NEEDS_AUTH.contains(instance.getCode())) {
            return;
        }
        // 规格缺失或解析失败时按空配置处理，只有明确开启鉴权的实例才通过此项检查。
        if (!Boolean.TRUE.equals(parseSpec(instance.getSpecJson()).get("authEnabled"))) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "实例没有开启鉴权，请重建并在创建时勾选「开启鉴权」");
        }
    }

    private static void requireNotReserved(String code, String username) {
        Set<String> reserved = RESERVED.getOrDefault(code, Set.of());
        if (username != null && reserved.contains(username)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "内置账号不允许新建或删除：" + username);
        }
    }

    private MiddlewareUserListRequestDTO listDto(PlatformMiddlewareInstance instance) {
        MiddlewareUserListRequestDTO dto = new MiddlewareUserListRequestDTO();
        dto.setInstanceId(instance.getId());
        dto.setClusterId(instance.getClusterId());
        dto.setNamespace(instance.getNamespace());
        dto.setName(instance.getName());
        dto.setTenantId(instance.getTenantId());
        return dto;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseSpec(String specJson) {
        if (specJson == null || specJson.isBlank()) {
            return Map.of();
        }
        try {
            return jsonMapper.readValue(specJson, Map.class);
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    private static String randomPassword() {
        byte[] bytes = new byte[18];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
