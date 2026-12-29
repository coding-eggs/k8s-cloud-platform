package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Issue;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Policy;
import com.google.common.net.InetAddresses;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/** 集中处理证书操作的输入规则。 */
final class CertificateRules {
    private static final Pattern LABEL = Pattern.compile("[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?");
    private CertificateRules() {}

    static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, message);
    }

    static void namespace(String ns) {
        if (ns == null || !LABEL.matcher(ns).matches()) {
            throw invalid("请选择有效的命名空间");
        }
    }

    static void name(String value) {
        if (value == null || value.isBlank() || value.length() > 253) {
            throw invalid("请填写有效的资源名称");
        }
        for (String label : value.split("\\.", -1)) {
            if (!LABEL.matcher(label).matches()) {
                throw invalid("名称每段只支持小写字母、数字和中间的短横线，最长 63 个字符");
            }
        }
    }

    static void issuer(String kind, String issuer) {
        if (!"Issuer".equals(kind) && !"ClusterIssuer".equals(kind)) {
            throw invalid("请选择签发者类型");
        }
        name(issuer);
    }

    /** 整理证书覆盖的名称。 */
    private static List<String> names(List<String> entries, boolean ip) {
        if (entries == null) {
            return List.of();
        }
        if (entries.size() > 100) {
            throw invalid("DNS 和 IP 地址各最多 100 个");
        }
        LinkedHashSet<String> result = new LinkedHashSet<String>();
        for (String entry : entries) {
            if (entry == null || entry.isBlank()) {
                throw invalid("DNS 或 IP 地址不能为空");
            }
            String v = entry.strip().toLowerCase(Locale.ROOT);
            if (ip) {
                if (v.contains("%") || !InetAddresses.isInetAddress(v)) {
                    throw invalid("请填写有效的 IPv4 或 IPv6 地址");
                }
                v = InetAddresses.toAddrString(InetAddresses.forString(v));
            } else {
                String host = v.startsWith("*.") ? v.substring(2) : v;
                if (v.length() > 253 || host.matches("[0-9.]+")) {
                    throw invalid("请填写有效的 DNS 名称，IP 请单独填写");
                }
                name(host);
            }
            result.add(v);
        }
        return List.copyOf(result);
    }

    static Policy validate(Policy p) {
        issuer(p.issuerKind(), p.issuerName());
        // 策略的 DNS 模式忽略大小写并去重，保留合法的通配符前缀。
        List<String> dns = names(p.dnsPatterns(), false);
        // IP 按地址规范化再去重，后续按规范化后的完整地址核对授权。
        List<String> ips = names(p.ipAddresses(), true);
        if (dns.isEmpty() && ips.isEmpty()) {
            throw invalid("请至少授权一个 DNS 名称或 IP 地址");
        }
        if (p.maxDurationDays() < 2 || p.maxDurationDays() > 3650) {
            throw invalid("最长有效期应为 2 至 3650 天");
        }
        return new Policy(p.clusterId(), p.namespace(), true, p.issuerKind(), p.issuerName(),
                dns, ips, p.allowWildcard(), p.maxDurationDays());
    }

    static Issue validate(Issue in) {
        name(in.name());
        name(in.secretName());
        issuer(in.issuerKind(), in.issuerName());
        // 使用与授权策略相同的 DNS 规范化规则，校验结果也用于构建证书。
        List<String> dns = names(in.dnsNames(), false);
        // 将等价的 IP 写法归一化，DNS 和 IP 两组校验后不能同时为空。
        List<String> ips = names(in.ipAddresses(), true);
        if (dns.isEmpty() && ips.isEmpty()) {
            throw invalid("至少填写一个 DNS 名称或 IP 地址");
        }
        int days = in.durationDays() == null ? 90 : in.durationDays();
        int before = in.renewBeforeDays() == null ? 30 : in.renewBeforeDays();
        if (days < 2 || days > 3650 || before < 1 || before >= days) {
            throw invalid("有效期应为 2 至 3650 天，提前续期天数须大于零并小于有效期");
        }
        return new Issue(in.clusterId(), in.namespace(), in.name(), in.secretName(), in.issuerKind(),
                in.issuerName(), dns, ips, days, before, !Boolean.FALSE.equals(in.rotateKey()), in.resourceVersion());
    }

    static void authorize(Policy p, Issue request) {
        if (p == null || !p.enabled() || !p.clusterId().equals(request.clusterId()) ||
                !p.namespace().equals(request.namespace()) || !p.issuerKind().equals(request.issuerKind()) ||
                !p.issuerName().equals(request.issuerName())) {
            throw invalid("该命名空间未授权此签发者");
        }
        if (request.durationDays() > p.maxDurationDays()) {
            throw invalid("证书有效期超过签发策略上限");
        }
        if (!p.ipAddresses().containsAll(request.ipAddresses())) {
            throw invalid("IP 地址不在授权范围内");
        }
        for (String dns : request.dnsNames()) {
            boolean wildcard = dns.startsWith("*.");
            if (wildcard && !p.allowWildcard()) {
                throw invalid("签发策略不允许申请通配符证书");
            }
            int dot = dns.indexOf('.');
            if (!p.dnsPatterns().contains(dns) && (wildcard || dot < 1 || !p.dnsPatterns().contains("*" + dns.substring(dot)))) {
                throw invalid("DNS 名称不在授权范围内：" + dns);
            }
        }
    }
}
