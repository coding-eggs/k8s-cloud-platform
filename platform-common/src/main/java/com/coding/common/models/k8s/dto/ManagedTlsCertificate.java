package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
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
    @Schema(name = "ManagedTlsCertificateQuery", description = "托管 TLS 证书的查询范围")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace) implements Scoped {}
    /**
     * 查询可挂载的证书。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param tenantId 租户标识
     */
    @Schema(description = "查询可挂载 TLS 证书的条件")
    public record MountQuery(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "租户标识") String tenantId) implements Scoped {}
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
    @Schema(description = "可挂载的 TLS 证书及其凭据、签发方与有效期")
    public record Mountable(
            @Schema(description = "证书名称") String name,
            @Schema(description = "Secret 名称") String secretName,
            @Schema(description = "签发机构类型") String issuerKind,
            @Schema(description = "签发机构名称") String issuerName,
            @Schema(description = "证书覆盖的域名") List<String> dnsNames,
            @Schema(description = "证书覆盖的 IP 地址") List<String> ipAddresses,
            @Schema(description = "证书是否就绪") boolean ready,
            @Schema(description = "状态说明") String message,
            @Schema(description = "证书到期时间") String notAfter,
            @Schema(description = "续期时间") String renewalTime,
            @Schema(description = "是否包含 CA 证书") boolean hasCa) {}
    /**
     * 定位待查引用的证书。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param name 待查询引用的证书名称
     */
    @Schema(description = "查询指定 TLS 证书使用情况的条件")
    public record UsageQuery(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "待查询引用的证书名称") String name) implements Scoped {}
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
    @Schema(description = "引用 TLS 证书凭据的资源、容器和挂载位置")
    public record Usage(
            @Schema(description = "Secret 名称") String secretName,
            @Schema(description = "引用资源类型") String kind,
            @Schema(description = "引用资源名称") String name,
            @Schema(description = "关联应用标识") String application,
            @Schema(description = "关联服务键") String service,
            @Schema(description = "使用证书的容器") String container,
            @Schema(description = "证书挂载路径") String mountPath,
            @Schema(description = "是否使用子路径挂载证书") boolean subPath) {}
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
    @Schema(name = "ManagedTlsCertificateIssue", description = "TLS 证书签发目标、有效期与续期配置")
    public record Issue(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "证书名称") String name,
            @Schema(description = "Secret 名称") String secretName,
            @Schema(description = "签发机构类型") String issuerKind,
            @Schema(description = "签发机构名称") String issuerName,
            @Schema(description = "申请的域名") List<String> dnsNames,
            @Schema(description = "申请的 IP 地址") List<String> ipAddresses,
            @Schema(description = "有效期天数") Integer durationDays,
            @Schema(description = "到期前提前续期的天数") Integer renewBeforeDays,
            @Schema(description = "是否轮换私钥") Boolean rotateKey,
            @Schema(description = "资源版本号") String resourceVersion)
            implements Scoped {}
    /**
     * 定位证书操作对象。
     *
     * @param clusterId 集群标识
     * @param namespace 命名空间名称
     * @param name 待操作的证书名称
     * @param resourceVersion 资源版本号
     */
    @Schema(description = "定位待操作 TLS 证书的请求")
    public record Action(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "待操作的证书名称") String name,
            @Schema(description = "资源版本号") String resourceVersion) implements Scoped {}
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
    @Schema(description = "TLS 证书签发机构的创建配置")
    public record IssuerSetup(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "签发机构资源类型") String kind,
            @Schema(description = "签发机构名称") String name,
            @Schema(description = "签发方式") String type,
            @Schema(description = "Secret 名称") String secretName,
            @Schema(description = "CA 绑定信息") String caBinding) implements Scoped {}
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
    @Schema(description = "TLS 证书签发范围与有效期限制")
    public record Policy(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "是否启用策略") boolean enabled,
            @Schema(description = "签发机构类型") String issuerKind,
            @Schema(description = "签发机构名称") String issuerName,
            @Schema(description = "允许的域名模式") List<String> dnsPatterns,
            @Schema(description = "允许的 IP 地址") List<String> ipAddresses,
            @Schema(description = "是否允许通配符域名") boolean allowWildcard,
            @Schema(description = "最长有效期天数") int maxDurationDays) implements Scoped {}

    /**
     * 签发方的种类、名称和就绪信息。
     *
     * @param kind 签发机构资源类型
     * @param name 签发机构名称
     * @param type 签发方式
     * @param ready 是否就绪
     * @param message 状态说明
     */
    @Schema(description = "TLS 证书签发机构的类型与就绪状态")
    public record Issuer(
            @Schema(description = "签发机构资源类型") String kind,
            @Schema(description = "签发机构名称") String name,
            @Schema(description = "签发方式") String type,
            @Schema(description = "是否就绪") boolean ready,
            @Schema(description = "状态说明") String message) {}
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
    @Schema(name = "ManagedTlsCertificateStatus", description = "托管 TLS 证书及关联凭据的当前状态")
    public record Status(
            @Schema(description = "证书名称") String name,
            @Schema(description = "Secret 名称") String secretName,
            @Schema(description = "签发机构类型") String issuerKind,
            @Schema(description = "签发机构名称") String issuerName,
            @Schema(description = "证书覆盖的域名") List<String> dnsNames,
            @Schema(description = "证书覆盖的 IP 地址") List<String> ipAddresses,
            @Schema(description = "有效期天数") int durationDays,
            @Schema(description = "到期前提前续期的天数") int renewBeforeDays,
            @Schema(description = "是否轮换私钥") boolean rotateKey,
            @Schema(description = "资源版本号") String resourceVersion,
            @Schema(description = "证书是否就绪") boolean ready,
            @Schema(description = "状态说明") String message,
            @Schema(description = "证书到期时间") String notAfter,
            @Schema(description = "续期时间") String renewalTime,
            @Schema(description = "是否包含 CA 证书") boolean hasCa,
            @Schema(description = "是否允许编辑") boolean editable) {}
    /**
     * 仅平台管理员可见。已分配的集群 CA 空间须在创建签发者时确认当前归属。
     *
     * @param tenantName 租户名称
     * @param binding CA 存储绑定信息
     * @param blockedReason 阻断使用的原因
     */
    @Schema(description = "集群 CA 存储空间的归属与绑定情况")
    public record CaStorage(
            @Schema(description = "租户名称") String tenantName,
            @Schema(description = "CA 存储绑定信息") String binding,
            @Schema(description = "阻断使用的原因") String blockedReason) {}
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
    @Schema(name = "ManagedTlsCertificateView", description = "托管 TLS 证书、签发机构与签发策略概览")
    public record View(
            @Schema(description = "签发机构列表") List<Issuer> issuers,
            @Schema(description = "证书列表") List<Status> certificates,
            @Schema(description = "签发策略") Policy policy,
            @Schema(description = "集群级资源所在的命名空间") String clusterResourceNamespace,
            @Schema(description = "集群 CA 信息") CaStorage clusterCa,
            @Schema(description = "本地 CA 不可用的原因") String localCaBlockedReason) {}
}
