package com.coding.common.security;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.models.k8s.dto.ServicePortDTO;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 同一份端口规则用于 API 分配前和执行端写入前。旧端口豁免只取自同一 Service 的线上规格。 */
public final class ServicePortPolicy {
    private ServicePortPolicy() {}

    /** 判断当前服务类型是否需要端口配置。 */
    public static boolean needsPorts(ServiceDTO s) {
        return "NodePort".equals(s.getType()) || ("LoadBalancer".equals(s.getType())
                && !Boolean.FALSE.equals(s.getAllocateLoadBalancerNodePorts()));
    }

    /** 判断是否需要健康检查端口。 */
    public static boolean needsHealthPort(ServiceDTO s) {
        return "LoadBalancer".equals(s.getType()) && "Local".equals(s.getExternalTrafficPolicy());
    }

    /** 统一读取服务端口列表，处理服务或端口配置缺失的情况。 */
    public static List<ServicePortDTO> ports(ServiceDTO s) {
        return s == null || s.getPorts() == null ? List.of() : s.getPorts();
    }

    private static String protocol(ServicePortDTO p) {
        return p.getProtocol() == null || p.getProtocol().isBlank() ? "TCP" : p.getProtocol();
    }

    /** 按端口和协议匹配已有服务端口，读取可沿用的 NodePort。 */
    public static Integer previous(ServiceDTO live, ServicePortDTO next) {
        for (ServicePortDTO p : ports(live)) {
            if (Objects.equals(p.getPort(), next.getPort()) && protocol(p).equals(protocol(next))) {
                return p.getNodePort();
            }
        }
        return null;
    }

    /** 校验服务端口组合。 */
    public static Set<Integer> validate(ServiceDTO s, ServiceDTO live, boolean allowAllocation) {
        boolean lb = "LoadBalancer".equals(s.getType());
        boolean nodePort = "NodePort".equals(s.getType());
        Set<Integer> reserved = new HashSet<>();
        Set<String> keys = new HashSet<>();
        for (ServicePortDTO p : ports(s)) {
            if (p == null) {
                throw invalid("Service 端口不能为空");
            }
            Integer n = p.getNodePort();
            if (n == null) {
                if (!allowAllocation && needsPorts(s)) {
                    throw invalid("缺少平台分配的 NodePort，请重新保存");
                }
                continue;
            }
            if (!lb && !nodePort) {
                throw invalid("只有 NodePort 或 LoadBalancer 服务可以设置 nodePort");
            }
            // 仅当线上同一服务端口、同一协议的 NodePort 未变时，才按沿用旧端口校验。
            BusinessResourcePolicy.checkNodePort(n, n.equals(previous(live, p)));
            if (!keys.add(protocol(p) + "/" + n)) {
                throw invalid("同一协议的 NodePort 重复：" + n);
            }
            reserved.add(n);
        }
        Integer health = s.getHealthCheckNodePort();
        if (health != null) {
            if (!needsHealthPort(s)) {
                throw invalid("只有 Local 模式的 LoadBalancer 可以配置健康检查端口");
            }
            // 健康检查端口单独与线上值比较，不能沿用业务端口的匹配结果。
            BusinessResourcePolicy.checkNodePort(health, live != null && health.equals(live.getHealthCheckNodePort()));
            if (!reserved.add(health)) {
                throw invalid("健康检查端口与业务端口重复：" + health);
            }
        } else if (!allowAllocation && needsHealthPort(s)) {
            throw invalid("缺少平台分配的健康检查端口，请重新保存");
        }
        return reserved;
    }

    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
