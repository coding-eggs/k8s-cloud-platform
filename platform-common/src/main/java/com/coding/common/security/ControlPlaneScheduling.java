package com.coding.common.security;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** 租户不能主动容忍控制面污点。普通选择器和亲和性由 Kubernetes 调度器处理。 */
public final class ControlPlaneScheduling {
    public static final List<String> ROLE_KEYS = List.of(
            "node-role.kubernetes.io/control-plane", "node-role.kubernetes.io/master");

    private ControlPlaneScheduling() {
    }

    /** 检查业务调度配置对控制平面节点的影响。 */
    public static void validate(Map<String, ?> spec) {
        if (spec == null || !(spec.get("tolerations") instanceof List<?> tolerations)) {
            return;
        }
        for (Object raw : tolerations) {
            if (raw instanceof Map<?, ?> item) {
                validateToleration(Objects.toString(item.get("key"), ""), Objects.toString(item.get("operator"), ""));
            }
        }
    }

    /** 检查容忍项是否可能匹配控制平面污点。 */
    public static void validateToleration(String key, String operator) {
        String name = Objects.toString(key, "").trim();
        if (ROLE_KEYS.contains(name)) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "租户不能添加控制面污点容忍，请移除 " + name);
        }
        if (name.isEmpty() && "Exists".equals(Objects.toString(operator, "").trim())) {
            throw new CloudPlatformException(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION,
                    "空键 Exists 会容忍控制面污点，请指定需要容忍的业务污点键");
        }
    }
}
