package com.coding.common.security;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 租户控制面调度限制。调用方负责检查集群开关与身份，传入 PodSpec 或工作负载的调度字段。
 * 此处只判断角色标签、选择条件和污点容忍。节点名称是否属于控制面需在目标集群核实。
 */
public final class ControlPlaneScheduling {
    public static final List<String> ROLE_KEYS = List.of(
            "node-role.kubernetes.io/control-plane", "node-role.kubernetes.io/master");

    private ControlPlaneScheduling() {
    }

    public static void validate(Map<String, ?> spec) {
        if (spec == null) return;
        for (Object raw : list(spec.get("tolerations"))) {
            var toleration = map(raw);
            String key = text(toleration.get("key"));
            if (ROLE_KEYS.contains(key)) {
                throw denied("请移除控制面污点容忍 " + key);
            }
            if (key.isEmpty() && "Exists".equals(text(toleration.get("operator")))) {
                throw denied("空键 Exists 会容忍控制面污点，请指定需要容忍的业务污点键");
            }
        }
        for (String key : ROLE_KEYS) {
            if (map(spec.get("nodeSelector")).containsKey(key)) {
                throw denied("请移除节点选择器中的控制面标签 " + key);
            }
        }
        var affinity = map(map(spec.get("affinity")).get("nodeAffinity"));
        // 原生 PodSpec 使用全名，平台工作负载和应用草稿使用 required / preferred。
        for (String field : List.of("requiredDuringSchedulingIgnoredDuringExecution", "required")) {
            for (Object term : list(map(affinity.get(field)).get("nodeSelectorTerms"))) {
                validateTerm(map(term));
            }
        }
        for (String field : List.of("preferredDuringSchedulingIgnoredDuringExecution", "preferred")) {
            for (Object term : list(affinity.get(field))) {
                validateTerm(map(map(term).get("preference")));
            }
        }
    }

    private static void validateTerm(Map<?, ?> term) {
        for (Object raw : list(term.get("matchExpressions"))) {
            var expression = map(raw);
            String key = text(expression.get("key"));
            String operator = text(expression.get("operator"));
            if (ROLE_KEYS.contains(key) && !"DoesNotExist".equals(operator) && !"NotIn".equals(operator)) {
                throw denied("请移除节点亲和性中选取控制面标签 " + key + " 的条件");
            }
        }
    }

    private static Map<?, ?> map(Object value) {
        return value instanceof Map<?, ?> m ? m : Map.of();
    }

    private static List<?> list(Object value) {
        return value instanceof List<?> l ? l : List.of();
    }

    private static String text(Object value) {
        return Objects.toString(value, "").trim();
    }

    private static CloudPlatformException denied(String message) {
        return new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION, "当前集群禁止租户调度到控制面，" + message);
    }
}
