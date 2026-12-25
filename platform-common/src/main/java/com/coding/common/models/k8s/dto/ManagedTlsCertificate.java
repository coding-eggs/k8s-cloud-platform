package com.coding.common.models.k8s.dto;

import java.util.List;

/** 只传递签发配置和状态，不传递 Secret 内容或原始证书请求。 */
public final class ManagedTlsCertificate {
    private ManagedTlsCertificate() {}

    /** 提供证书操作的集群和命名空间范围。 */
    public interface Scoped {
        /**
         * 获取证书所在集群的标识。
         *
         * @return 集群 ID
         */
        String clusterId();
        /**
         * 获取证书所属的命名空间。
         *
         * @return 命名空间
         */
        String namespace();
    }

    /**
     * 指定证书查询的目标空间。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     */
    public record Query(String clusterId, String namespace) implements Scoped {}
    /**
     * 查询可挂载的证书。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param tenantId 租户标识
     */
    public record MountQuery(String clusterId, String namespace, String tenantId) implements Scoped {}
    /**
     * 可挂载证书及对应凭据和签发方。
     *
     * @param name 证书名称
     * @param secretName Secret 名称
     * @param issuerKind 签发机构类型
     * @param issuerName 签发机构名称
     * @param dnsNames 证书覆盖的域名
     * @param ipAddresses 证书覆盖的 IP 地址
     * @param ready 证书是否就绪
     * @param message 状态说明
     * @param notAfter 证书到期时间
     * @param renewalTime 续期时间
     * @param hasCa 是否包含 CA 证书
     */
    public record Mountable(String name, String secretName, String issuerKind, String issuerName,
                            List<String> dnsNames, List<String> ipAddresses, boolean ready, String message,
                            String notAfter, String renewalTime, boolean hasCa) {}
    /**
     * 定位待查引用的证书。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param name 待查询引用的证书名称
     */
    public record UsageQuery(String clusterId, String namespace, String name) implements Scoped {}
    /**
     * 引用证书凭据的资源信息。
     *
     * @param secretName Secret 名称
     * @param kind 引用资源类型
     * @param name 引用资源名称
     * @param application 关联应用标识
     * @param service 关联服务键
     * @param container 使用证书的容器
     * @param mountPath 证书挂载路径
     * @param subPath 是否使用子路径挂载证书
     */
    public record Usage(String secretName, String kind, String name, String application, String service,
                        String container, String mountPath, boolean subPath) {}
    /**
     * 证书签发所需的目标和配置。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param name 证书名称
     * @param secretName Secret 名称
     * @param issuerKind 签发机构类型
     * @param issuerName 签发机构名称
     * @param dnsNames 申请的域名
     * @param ipAddresses 申请的 IP 地址
     * @param durationDays 有效期天数
     * @param renewBeforeDays 到期前提前续期的天数
     * @param rotateKey 是否轮换私钥
     * @param resourceVersion 资源版本号
     */
    public record Issue(String clusterId, String namespace, String name, String secretName,
                        String issuerKind, String issuerName, List<String> dnsNames, List<String> ipAddresses,
                        Integer durationDays, Integer renewBeforeDays, Boolean rotateKey, String resourceVersion)
            implements Scoped {}
    /**
     * 定位证书操作对象。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param name 待操作的证书名称
     * @param resourceVersion 资源版本号
     */
    public record Action(String clusterId, String namespace, String name, String resourceVersion) implements Scoped {}
    /**
     * 创建签发方所需的配置。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param kind 签发机构资源类型
     * @param name 签发机构名称
     * @param type 签发方式
     * @param secretName Secret 名称
     * @param caBinding CA 绑定信息
     */
    public record IssuerSetup(String clusterId, String namespace, String kind, String name, String type,
                              String secretName, String caBinding) implements Scoped {}
    /**
     * 指定范围内的证书使用策略。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param enabled 是否启用策略
     * @param issuerKind 签发机构类型
     * @param issuerName 签发机构名称
     * @param dnsPatterns 允许的域名模式
     * @param ipAddresses 允许的 IP 地址
     * @param allowWildcard 是否允许通配符域名
     * @param maxDurationDays 最长有效期天数
     */
    public record Policy(String clusterId, String namespace, boolean enabled, String issuerKind, String issuerName,
                         List<String> dnsPatterns, List<String> ipAddresses, boolean allowWildcard,
                         int maxDurationDays) implements Scoped {}

    /**
     * 签发方的种类、名称和就绪信息。
     *
     * @param kind 签发机构资源类型
     * @param name 签发机构名称
     * @param type 签发方式
     * @param ready 是否就绪
     * @param message 状态说明
     */
    public record Issuer(String kind, String name, String type, boolean ready, String message) {}
    /**
     * 证书及关联凭据的当前状态。
     *
     * @param name 证书名称
     * @param secretName Secret 名称
     * @param issuerKind 签发机构类型
     * @param issuerName 签发机构名称
     * @param dnsNames 证书覆盖的域名
     * @param ipAddresses 证书覆盖的 IP 地址
     * @param durationDays 有效期天数
     * @param renewBeforeDays 到期前提前续期的天数
     * @param rotateKey 是否轮换私钥
     * @param resourceVersion 资源版本号
     * @param ready 证书是否就绪
     * @param message 状态说明
     * @param notAfter 证书到期时间
     * @param renewalTime 续期时间
     * @param hasCa 是否包含 CA 证书
     * @param editable 是否允许编辑
     */
    public record Status(String name, String secretName, String issuerKind, String issuerName,
                         List<String> dnsNames, List<String> ipAddresses, int durationDays, int renewBeforeDays,
                         boolean rotateKey, String resourceVersion, boolean ready, String message, String notAfter,
                         String renewalTime, boolean hasCa, boolean editable) {}
    /**
     * 仅平台管理员可见。已分配的集群 CA 空间须在创建签发者时确认当前归属。
     *
     * @param tenantName 租户名称
     * @param binding CA 存储绑定信息
     * @param blockedReason 阻断使用的原因
     */
    public record CaStorage(String tenantName, String binding, String blockedReason) {}
    /**
     * 证书、签发方和策略的组合视图。
     *
     * @param issuers 签发机构列表
     * @param certificates 证书列表
     * @param policy 签发策略
     * @param clusterResourceNamespace 集群级资源所在的命名空间
     * @param clusterCa 集群 CA 信息
     * @param localCaBlockedReason 本地 CA 不可用的原因
     */
    public record View(List<Issuer> issuers, List<Status> certificates, Policy policy, String clusterResourceNamespace,
                       CaStorage clusterCa, String localCaBlockedReason) {}
}
