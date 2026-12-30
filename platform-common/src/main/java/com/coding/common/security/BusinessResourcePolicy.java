package com.coding.common.security;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import org.springframework.util.function.SingletonSupplier;

import java.util.List;
import java.util.function.BooleanSupplier;

/** 业务资源配置校验。受限配置只认服务端核实的操作人，不依赖资源创建人或所使用的集群客户端。 */
public final class BusinessResourcePolicy {
    private BusinessResourcePolicy() {}

    public static final List<String> RESTRICTED_VOLUMES = List.of("hostPath", "nfs", "csi");
    public static final int NODE_PORT_MIN = 30000;
    public static final int NODE_PORT_MAX = 32767;

    /**
     * 为一次资源校验创建延迟查询，未涉及受限配置时无需查询平台角色。
     *
     * @param access 当前账号资格检查
     * @return 仅限本次操作使用的判断，禁止跨请求或跨发布阶段复用
     */
    public static BooleanSupplier forOperation(RestrictedResourceAccess access) {
        SingletonSupplier<Boolean> allowed = SingletonSupplier.of(access::canManage);
        return allowed::obtain;
    }

    /**
     * 应用和独立工作负载使用同一组受限卷规则，PVC 不受底层存储类型影响。
     *
     * @param name 卷名
     * @param type 卷类型
     * @param canManage 当前操作的管理员资格
     * @throws CloudPlatformException 当前操作人无权直接挂载该卷
     */
    public static void checkVolume(Object name, String type, BooleanSupplier canManage) {
        if (type != null && RESTRICTED_VOLUMES.contains(type) && !canManage.getAsBoolean()) {
            throw denied("volumes[" + name + "]." + type + " 只允许平台管理员使用，请移除该挂载或改用 PVC");
        }
    }

    /** 仅 LoadBalancer 和手填外部 IP 需要管理员资格，端口分配规则保持独立。 */
    public static void checkExposure(String type, List<String> externalIps, BooleanSupplier canManage) {
        boolean lb = "LoadBalancer".equals(type);
        if ((lb || externalIps != null && !externalIps.isEmpty()) && !canManage.getAsBoolean()) {
            throw denied((lb ? "LoadBalancer" : "externalIPs") + " 只允许平台管理员配置，请改用 ClusterIP、NodePort 或平台网关，并移除外部 IP");
        }
    }

    /** 检查业务服务的节点端口限制。 */
    public static void checkNodePort(int port, boolean retained) {
        if (!retained && (port < NODE_PORT_MIN || port > NODE_PORT_MAX)) {
            throw denied("新增或更换的 NodePort 必须在 " + NODE_PORT_MIN + "～" + NODE_PORT_MAX + " 之间，或留空由平台分配");
        }
    }

    private static CloudPlatformException denied(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
