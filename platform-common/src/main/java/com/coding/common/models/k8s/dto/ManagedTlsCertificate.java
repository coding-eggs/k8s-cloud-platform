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

    /** 指定证书查询的目标空间。 */
    public record Query(String clusterId, String namespace) implements Scoped {}
    /** 查询可挂载的证书。 */
    public record MountQuery(String clusterId, String namespace, String tenantId) implements Scoped {}
    /** 可挂载证书及对应凭据和签发方。 */
    public record Mountable(String name, String secretName, String issuerKind, String issuerName,
                            List<String> dnsNames, List<String> ipAddresses, boolean ready, String message,
                            String notAfter, String renewalTime, boolean hasCa) {}
    /** 定位待查引用的证书。 */
    public record UsageQuery(String clusterId, String namespace, String name) implements Scoped {}
    /** 引用证书凭据的资源信息。 */
    public record Usage(String secretName, String kind, String name, String application, String service,
                        String container, String mountPath, boolean subPath) {}
    /** 证书签发所需的目标和配置。 */
    public record Issue(String clusterId, String namespace, String name, String secretName,
                        String issuerKind, String issuerName, List<String> dnsNames, List<String> ipAddresses,
                        Integer durationDays, Integer renewBeforeDays, Boolean rotateKey, String resourceVersion)
            implements Scoped {}
    /** 定位证书操作对象。 */
    public record Action(String clusterId, String namespace, String name, String resourceVersion) implements Scoped {}
    /** 创建签发方所需的配置。 */
    public record IssuerSetup(String clusterId, String namespace, String kind, String name, String type,
                              String secretName, String caBinding) implements Scoped {}
    /** 指定范围内的证书使用策略。 */
    public record Policy(String clusterId, String namespace, boolean enabled, String issuerKind, String issuerName,
                         List<String> dnsPatterns, List<String> ipAddresses, boolean allowWildcard,
                         int maxDurationDays) implements Scoped {}

    /** 签发方的种类、名称和就绪信息。 */
    public record Issuer(String kind, String name, String type, boolean ready, String message) {}
    /** 证书及关联凭据的当前状态。 */
    public record Status(String name, String secretName, String issuerKind, String issuerName,
                         List<String> dnsNames, List<String> ipAddresses, int durationDays, int renewBeforeDays,
                         boolean rotateKey, String resourceVersion, boolean ready, String message, String notAfter,
                         String renewalTime, boolean hasCa, boolean editable) {}
    /** 仅平台管理员可见。已分配的集群 CA 空间须在创建签发者时确认当前归属。 */
    public record CaStorage(String tenantName, String binding, String blockedReason) {}
    /** 证书、签发方和策略的组合视图。 */
    public record View(List<Issuer> issuers, List<Status> certificates, Policy policy, String clusterResourceNamespace,
                       CaStorage clusterCa, String localCaBlockedReason) {}
}
