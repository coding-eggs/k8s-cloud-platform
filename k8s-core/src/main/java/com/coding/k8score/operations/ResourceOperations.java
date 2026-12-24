package com.coding.k8score.operations;

/**
 * K8s 资源操作基类，提供通用能力（apiVersion、创建、更新）
 */
public interface ResourceOperations<T> {

    /**
     * 获取资源所属的 API 版本。
     *
     * @return API 版本标识
     */
    String apiVersion();

    /**
     * 创建资源。
     *
     * @param resource 资源对象
     * @return 创建结果
     */
    T create(T resource);

    /**
     * 更新资源。
     *
     * @param resource 资源对象
     * @return 更新结果
     */
    T update(T resource);

}