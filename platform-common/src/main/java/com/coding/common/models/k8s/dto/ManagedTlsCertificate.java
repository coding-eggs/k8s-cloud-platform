package com.coding.common.models.k8s.dto;

import java.util.List;

/** 只传递签发配置和状态，不传递 Secret 内容或原始证书请求。 */
public final class ManagedTlsCertificate {
    private ManagedTlsCertificate() {}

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

    public record Query(String clusterId, String namespace) implements Scoped {}
    public record MountQuery(String clusterId, String namespace, String tenantId) implements Scoped {}
    public record Mountable(String name, String secretName, String issuerKind, String issuerName,
                            List<String> dnsNames, List<String> ipAddresses, boolean ready, String message,
                            String notAfter, String renewalTime, boolean hasCa) {}
    public record UsageQuery(String clusterId, String namespace, String name) implements Scoped {}
    public record Usage(String secretName, String kind, String name, String application, String service,
                        String container, String mountPath, boolean subPath) {}
    public record Issue(String clusterId, String namespace, String name, String secretName,
                        String issuerKind, String issuerName, List<String> dnsNames, List<String> ipAddresses,
                        Integer durationDays, Integer renewBeforeDays, Boolean rotateKey, String resourceVersion)
            implements Scoped {}
    public record Action(String clusterId, String namespace, String name, String resourceVersion) implements Scoped {}
    public record IssuerSetup(String clusterId, String namespace, String kind, String name, String type,
                              String secretName, String caBinding) implements Scoped {}
    public record Policy(String clusterId, String namespace, boolean enabled, String issuerKind, String issuerName,
                         List<String> dnsPatterns, List<String> ipAddresses, boolean allowWildcard,
                         int maxDurationDays) implements Scoped {}

    public record Issuer(String kind, String name, String type, boolean ready, String message) {}
    public record Status(String name, String secretName, String issuerKind, String issuerName,
                         List<String> dnsNames, List<String> ipAddresses, int durationDays, int renewBeforeDays,
                         boolean rotateKey, String resourceVersion, boolean ready, String message, String notAfter,
                         String renewalTime, boolean hasCa, boolean editable) {}
    /** 仅平台管理员可见。已分配的集群 CA 空间须在创建签发者时确认当前归属。 */
    public record CaStorage(String tenantName, String binding, String blockedReason) {}
    public record View(List<Issuer> issuers, List<Status> certificates, Policy policy, String clusterResourceNamespace,
                       CaStorage clusterCa, String localCaBlockedReason) {}
}
