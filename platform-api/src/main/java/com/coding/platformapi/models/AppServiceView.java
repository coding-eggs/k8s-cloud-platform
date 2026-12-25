package com.coding.platformapi.models;

import java.util.Map;

/**
 * 一个服务的期望配置；kind 由端口推导（有端口 SERVICE，无端口 WORKER）。
 * ingressPort：网关方式分到的对外端口（锁在分配表里，不在 desired 里）；没有为 null。
 *
 * @param key 服务键
 * @param kind 根据端口推导的服务类型
 * @param desired 服务期望配置
 * @param pendingDelete 是否待删除
 * @param version 乐观锁版本号
 * @param ingressPort 入口端口
 */
public record AppServiceView(String key, String kind, Map<String, Object> desired,
                             boolean pendingDelete, Integer version, Integer ingressPort) {
}
