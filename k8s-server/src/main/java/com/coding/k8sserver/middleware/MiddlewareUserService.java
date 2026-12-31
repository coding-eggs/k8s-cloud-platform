package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.middleware.MiddlewareUserCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCredentialDTO;
import com.coding.common.models.middleware.MiddlewareUserDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserListRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserPasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserRules;
import com.coding.common.models.middleware.MiddlewareUserView;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * 用户管理的执行层：按 code 分派到各家的 {@link MiddlewareUserAdapter}。
 *
 * <p>实例归属由 platform-api 校验，集群访问与实例详情使用同一套命名空间和身份判定。
 *
 * <p><b>口令去向</b>：平台建的账号写 Secret {@code <实例名>-users}（key = 用户名）；
 * 内置账号由适配器写回各自的凭据 Secret，**不进** {@code -users} ——
 * 否则"平台建的账号 = -users 里有 key"这条识别规则会把 root 也算进去。
 */
@Service
public class MiddlewareUserService {

    private final Map<String, MiddlewareUserAdapter> adapters;
    private final MiddlewareClients clients;

    /**
     * 按产品编码选择账号管理适配器。多个适配器声明同一编码时保留列表中的第一个。
     *
     * @param adapters 提供用户和角色操作的产品适配器，顺序决定重复编码的取舍
     * @param clients 按租户、集群和命名空间获取操作客户端
     */
    public MiddlewareUserService(List<MiddlewareUserAdapter> adapters, MiddlewareClients clients) {
        this.adapters = adapters.stream()
                .collect(Collectors.toMap(MiddlewareUserAdapter::code, Function.identity(), (a, b) -> a));
        this.clients = clients;
    }

    /** 列出中间件实例的用户。 */
    public List<MiddlewareUserView> list(String code, MiddlewareUserListRequestDTO req) {
        MiddlewareUserAdapter adapter = adapterFor(code);
        // 两类访问身份都先核实命名空间范围，再按实例引用交给对应产品查询。
        return adapter.list(clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace()),
                ref(req.getName(), req.getNamespace(), req.getInstanceId()));
    }

    /** 为目标中间件实例创建用户。 */
    public MiddlewareUserCredentialDTO create(String code, MiddlewareUserCreateRequestDTO req) {
        MiddlewareUserAdapter adapter = adapterFor(code);
        // 有用户适配器也可能仅支持改密，Redis 在进入创建逻辑前拒绝。
        requireCreatable(code);
        MiddlewareUserRules.requireUsername(req.getUsername());
        MiddlewareUserRules.requirePasswordLength(req.getPassword());

        // 依照目标空间选取客户端，创建账号和同步凭据都使用同一访问身份。
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        // 适配器返回"生效的口令"：Kafka 是 operator 生成的，和传进去的不一样
        String effective = adapter.create(client, ref(req.getName(), req.getNamespace(), req.getInstanceId()),
                req.getUsername(), req.getPassword(), req.getRole());
        // Kafka 已将实际口令和操作完成状态一起提交，避免公共写入覆盖并发更新。
        if (adapter.managesUsersSecret()) {
            return credential(req.getName(), req.getUsername(), effective);
        }
        String password = effective == null || effective.isBlank() ? req.getPassword() : effective;
        // 账号已经建出来了：Secret 写不进去只能显式报错让人工补，不回滚账号
        try {
            UsersSecret.put(client, req.getNamespace(), req.getName(),
                    req.getUsername(), password, req.getRole());
        } catch (RuntimeException e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "账号已创建，但凭据 Secret 同步失败，请核对凭据，勿重复创建", e);
        }
        return credential(req.getName(), req.getUsername(), password);
    }

    /** 变更中间件用户口令。 */
    public MiddlewareUserCredentialDTO changePassword(String code, MiddlewareUserPasswordRequestDTO req) {
        MiddlewareUserAdapter adapter = adapterFor(code);
        requirePasswordChangeable(code);
        MiddlewareUserRules.requirePasswordLength(req.getNewPassword());

        // 改密与随后核对平台凭据记录使用同一个已授权的客户端。
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        MiddlewareUserRef ref = ref(req.getName(), req.getNamespace(), req.getInstanceId());
        // 先让产品执行改密，优先使用其返回的实际口令，未返回时才采用请求值。
        String effective = adapter.changePassword(client, ref, req.getUsername(), req.getNewPassword());
        // 由适配器登记的口令不能回退到请求值，也不能再次覆盖已带版本提交的 Secret。
        if (adapter.managesUsersSecret()) {
            return credential(req.getName(), req.getUsername(), effective);
        }
        String password = effective == null || effective.isBlank() ? req.getNewPassword() : effective;
        try {
            // 读取和更新都在改密生效之后。内置账号的 Secret 由适配器维护，不新增平台账号条目。
            Secret registered = UsersSecret.read(client, req.getNamespace(), req.getName());
            if (UsersSecret.passwords(registered).containsKey(req.getUsername())) {
                // 在识别平台账号的同一份快照上同步口令，避免覆盖并发变更。
                UsersSecret.putPassword(client, req.getNamespace(), req.getName(), registered, req.getUsername(), password);
            }
        } catch (RuntimeException e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "口令已生效，凭据 Secret 同步状态未确认，请核对后再操作", e);
        }
        return credential(req.getName(), req.getUsername(), password);
    }

    /** 查询实例支持的角色。 */
    public List<String> roles(String code, MiddlewareUserListRequestDTO req) {
        MiddlewareUserAdapter adapter = adapterFor(code);
        // 将核实后的客户端和实例引用一同传入，支持按实例动态查询角色的产品。
        return adapter.roles(clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace()),
                ref(req.getName(), req.getNamespace(), req.getInstanceId()));
    }

    /** 删除中间件实例中的指定用户。 */
    public void drop(String code, MiddlewareUserDeleteRequestDTO req) {
        MiddlewareUserAdapter adapter = adapterFor(code);
        // Redis 只允许改密，删除前先核对产品是否提供账号删除能力。
        requireDeletable(code);
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        // 只删平台建的账号：不在 -users 里的（内置账号、别人手工建的）平台不接管
        Secret registered = UsersSecret.read(client, req.getNamespace(), req.getName());
        if (!UsersSecret.passwords(registered).containsKey(req.getUsername())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "账号 " + req.getUsername() + " 不是平台创建的，平台不接管（内置账号只能改口令）");
        }
        // 先删除产品中的实际账号，调用失败时不移除平台凭据记录。
        adapter.drop(client, ref(req.getName(), req.getNamespace(), req.getInstanceId()), req.getUsername());
        if (adapter.managesUsersSecret()) {
            return;
        }
        // 产品侧删除成功后，只清理当前账号在共用 Secret 中的记录。
        UsersSecret.remove(client, req.getNamespace(), req.getName(), registered, req.getUsername());
    }

    // ---------- 分派与规则 ----------

    MiddlewareUserAdapter adapterFor(String code) {
        MiddlewareUserAdapter adapter = code == null ? null : adapters.get(code);
        if (adapter == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "该中间件暂不支持用户管理");
        }
        return adapter;
    }

    void requireCreatable(String code) {
        if (isRedis(code)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Redis 不支持新增用户（opstree 不管理 ACL 用户），只支持修改口令");
        }
    }

    void requireDeletable(String code) {
        if (isRedis(code)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Redis 不支持删除用户，只支持修改口令");
        }
    }

    /** 目前各家都能改口令；留这个方法是为了 Kafka/Nacos 将来若关掉鉴权时有统一落点 */
    void requirePasswordChangeable(String code) {
        if (code == null || code.isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少中间件类型");
        }
    }

    private static boolean isRedis(String code) {
        return "redis".equals(code);
    }

    private static MiddlewareUserRef ref(String name, String namespace, String instanceId) {
        return new MiddlewareUserRef(name, namespace, instanceId);
    }

    private static MiddlewareUserCredentialDTO credential(String instanceName, String username, String password) {
        MiddlewareUserCredentialDTO dto = new MiddlewareUserCredentialDTO();
        dto.setUsername(username);
        dto.setPassword(password);
        dto.setSecretName(UsersSecret.name(instanceName));
        dto.setSecretKey(username);
        return dto;
    }
}
