package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareUserView;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.List;

/**
 * 一款中间件的用户管理实现。
 *
 * <p>与 {@link MiddlewareAdapter} 同形：**不抽公共基类**，只约定最小接口面，按 code 分派。
 * 执行通道各家不同（PG 走 CRD、ES/RabbitMQ/Milvus 走 HTTP、MySQL 走 Pod exec、Redis 走 Secret+重启），
 * 由实现自己决定。
 */
public interface MiddlewareUserAdapter {

    /**
     * 获取适配器支持的中间件编码。
     *
     * @return 中间件编码
     */
    String code();

    /**
     * 指示账号操作是否已由适配器同步平台凭据。
     *
     * @return 需要将操作进度与平台凭据一起提交时返回 true，其他产品由公共服务登记
     */
    default boolean managesUsersSecret() {
        return false;
    }

    /**
     * 列出中间件实例的账号。
     *
     * @param client 访问目标集群的 Kubernetes 客户端
     * @param ref 目标中间件实例引用
     * @return 内置账号和平台创建的账号列表，不含明文口令
     */
    List<MiddlewareUserView> list(KubernetesClient client, MiddlewareUserRef ref);

    /**
     * 建账号，返回**生效的口令**：多数中间件就是传入的那个；
     * Kafka 是 operator 生成的（平台传入的会被忽略），必须回传真实的那个。
     *
     * @param client 访问目标集群的 Kubernetes 客户端
     * @param ref 目标中间件实例引用
     * @param username 待创建的用户名
     * @param password 请求设置的初始口令
     * @param role 请求授予的账号角色，具体取值由中间件决定
     * @return 创建后实际生效的口令
     */
    String create(KubernetesClient client, MiddlewareUserRef ref, String username, String password, String role);

    /**
     * 删除中间件实例中的指定用户。
     *
     * @param client Kubernetes 客户端
     * @param ref 中间件实例引用
     * @param username 用户名
     */
    void drop(KubernetesClient client, MiddlewareUserRef ref, String username);

    /**
     * 修改账号口令，沿用 {@link #create} 的口令返回约定。
     *
     * @param client 访问目标集群的 Kubernetes 客户端
     * @param ref 目标中间件实例引用
     * @param username 待修改口令的用户名
     * @param newPassword 请求设置的新口令
     * @return 修改后实际生效的口令，可能由中间件的 Operator 生成
     */
    String changePassword(KubernetesClient client, MiddlewareUserRef ref, String username, String newPassword);

    /** 可选角色（只读 / 读写 / 管理员…）；没有角色概念的实例返回空列表 */
    default List<String> roles(KubernetesClient client, MiddlewareUserRef ref) {
        return List.of();
    }
}
