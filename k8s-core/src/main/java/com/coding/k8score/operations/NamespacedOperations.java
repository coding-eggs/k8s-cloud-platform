package com.coding.k8score.operations;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.List;

/**
 * 命名空间级别的资源操作（如 Deployment、RoleBinding、ServiceAccount）
 */
public interface NamespacedOperations<T> extends ResourceOperations<T> {

    /**
     * 查询指定命名空间中的资源列表。
     *
     * @param namespace 目标命名空间
     * @param labelSelector Kubernetes 原生标签选择器，原样透传，留空时不按标签过滤
     * @param fieldSelector Kubernetes 字段选择器，留空时不按字段过滤
     * @return 目标命名空间内符合查询条件的资源列表
     */
    List<T> list(String namespace, String labelSelector, String fieldSelector);

    /**
     * 跨全部命名空间列举（平台侧动作，{@code inAnyNamespace()} 语义）。
     * <p>
     * <b>只有 admin client 能真正执行</b>：租户 SA 只有 per-namespace 的 RoleBinding，集群范围的 list 需要
     * 集群级权限，用租户 client 调会被 K8s 直接 Forbidden —— 是<b>响亮</b>的失败，不是静默只返回自己的那些。
     * 调用方侧的身份闸门在 k8s-server 的 {@code ResourceAccessResolver#assertPlatformSide}
     * （要求 PLATFORM_SCOPE），暴露闸门在 platform-api 的权限表（配了码才有路径可达）。
     * <p>
     * <b>本方法实现与否 = 本资源是否支持跨命名空间列举</b>：默认实现抛业务异常，绝不静默降级成
     * 单命名空间 list（那会把"不支持"伪装成"支持"，返回一份看起来正常却不完整的数据）。
     * 新增支持只需覆写本方法 + 在 platform-api 侧加路径与权限行。
     */
    default List<T> listAll(String labelSelector, String fieldSelector) {
        throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                "本资源不支持跨命名空间列举（" + getClass().getSimpleName() + " 未实现 listAll）");
    }

    /**
     * 按名称读取命名空间级资源。
     *
     * @param namespace 命名空间
     * @param name 名称
     * @return 资源对象
     */
    T get(String namespace, String name);

    /**
     * 按名称删除命名空间级资源。
     *
     * @param namespace 命名空间
     * @param name 名称
     */
    void delete(String namespace, String name);

    /**
     * 获取命名空间级资源的 YAML 表示。
     *
     * @param namespace 命名空间
     * @param name 名称
     * @return 资源的 YAML 文本
     */
    String yaml(String namespace, String name);

    /**
     * 取消一次运行（**不删对象** —— 删了历史就没了）。
     *
     * <p>默认不支持，与 {@link #listAll} 同一条判断：「不支持」必须**响亮**，
     * 不能静默变成一个 no-op 让调用方以为取消成功了。
     */
    default void cancel(String namespace, String name) {
        throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                "本资源不支持取消（" + getClass().getSimpleName() + " 未实现 cancel）");
    }

}