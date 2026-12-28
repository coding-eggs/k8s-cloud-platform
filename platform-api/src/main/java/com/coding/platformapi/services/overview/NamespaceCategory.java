package com.coding.platformapi.services.overview;

import com.coding.platformapi.configs.NamespaceProtectionProperties;
import com.coding.platformapi.models.overview.PlatformOverviewView.Namespaces;

import java.util.Set;

/** 系统分类优先，系统名单与命名空间写保护共用配置。 */
public enum NamespaceCategory {
    /** 受保护的系统空间。 */
    SYSTEM,
    /** 有分配记录的非系统空间。 */
    ALLOCATED,
    /** 无分配记录的非系统空间。 */
    UNALLOCATED;

    /** 平台与集群概览共用名单和分类优先级，空空间也计入分布。 */
    static Namespaces count(Iterable<String> names, Set<String> allocated, NamespaceProtectionProperties protection) {
        long assigned = 0;
        long free = 0;
        long system = 0;
        for (String name : names) {
            switch (of(name, allocated, protection)) {
                case SYSTEM -> system++;
                case ALLOCATED -> assigned++;
                case UNALLOCATED -> free++;
            }
        }
        return new Namespaces(assigned, free, system);
    }

    /**
     * 按命名空间保护与分配情况归类，缺少命名空间时归为未分配。
     *
     * @param namespace 资源所属的命名空间
     * @param allocated 当前集群有分配记录的空间名称
     * @param protection 平台系统空间保护配置
     * @return 系统、已分配或未分配类别
     */
    public static NamespaceCategory of(String namespace, Set<String> allocated, NamespaceProtectionProperties protection) {
        if (namespace == null) {
            return UNALLOCATED;
        }
        if (protection.isProtected(namespace)) {
            return SYSTEM;
        }
        return allocated.contains(namespace) ? ALLOCATED : UNALLOCATED;
    }
}
