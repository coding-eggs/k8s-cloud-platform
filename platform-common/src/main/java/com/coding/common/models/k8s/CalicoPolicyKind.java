package com.coding.common.models.k8s;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

import java.util.regex.Pattern;

/** 固定的 Calico 集群级 API 白名单。不可通过请求体指定 GVR 或任意代理路径。 */
public enum CalicoPolicyKind {
    GLOBAL_NETWORK_POLICY("globalnetworkpolicy"),
    HOST_ENDPOINT("hostendpoint");

    private static final Pattern NAME = Pattern.compile("[a-z0-9](?:[-a-z0-9.]*[a-z0-9])?");
    private final String segment;

    CalicoPolicyKind(String segment) { this.segment = segment; }

    public static CalicoPolicyKind fromSegment(String segment) {
        for (CalicoPolicyKind kind : values()) {
            if (kind.segment.equals(segment)) {
                return kind;
            }
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "不支持的 Calico 资源");
    }

    public String path() { return "/calico/" + segment; }
    public String path(String name) { return path() + "/" + checkedName(name); }

    public static String checkedName(String name) {
        if (name == null || name.length() > 253 || !NAME.matcher(name).matches() || name.contains("..")) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Calico 资源名称无效，请使用小写字母、数字、连字符和点");
        }
        return name;
    }
}
