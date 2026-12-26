package com.coding.k8score.operations;

import java.util.List;

/**
 * 集群级别的资源操作（如 ClusterRole），不涉及命名空间参数
 */
public interface ClusterOperations<T> extends ResourceOperations<T> {

    /**
     * 查询集群级资源列表。
     *
     * @param labelSelector Kubernetes 原生标签选择器，原样透传，留空时不按标签过滤
     * @param fieldSelector Kubernetes 字段选择器，留空时不按字段过滤
     * @return 符合查询条件的集群级资源列表
     */
    List<T> list(String labelSelector, String fieldSelector);

    /**
     * 按名称读取集群级资源。
     *
     * @param name 名称
     * @return 资源对象
     */
    T get(String name);

    /**
     * 按名称删除集群级资源。
     *
     * @param name 名称
     */
    void delete(String name);

    /**
     * 获取集群级资源的 YAML 表示。
     *
     * @param name 名称
     * @return 资源的 YAML 文本
     */
    String yaml(String name);
}