package com.coding.platformapi.services;

import java.util.List;
import java.util.Map;

/** 组件探测和业务请求共用的 Calico API 版本要求。 */
enum CalicoApi {
    /** 要求集群提供 {@code projectcalico.org/v3}。 */
    V3("network"),
    /** 同时依赖公共 v3 API 的地址池、保留段和旧版 CRD v1 的 IPAMBlock。 */
    IPAM("ipam"),
    /** 公共 v3 API 或旧版 CRD v1 任一可用即可通过策略功能的版本检查。 */
    POLICY("network");

    final String feature;

    CalicoApi(String feature) {
        this.feature = feature;
    }

    String unavailableReason(Map<String, List<String>> groups) {
        if (groups.isEmpty()) {
            return "暂时无法获取集群 API 能力，请重新探测";
        }
        List<String> v3 = groups.get("projectcalico.org");
        List<String> crd = groups.get("crd.projectcalico.org");
        boolean hasV3 = v3 != null && v3.contains("v3");
        boolean hasCrd = crd != null && crd.contains("v1");
        // 策略接口只需探测到任一版本，IPAM 则要求两个 API 组的对应版本都可用。
        String missing = switch (this) {
            case V3 -> hasV3 ? null : "projectcalico.org/v3";
            case POLICY -> hasV3 || hasCrd ? null : "projectcalico.org/v3 或 crd.projectcalico.org/v1";
            case IPAM -> !hasV3 ? "projectcalico.org/v3" : (!hasCrd ? "crd.projectcalico.org/v1" : null);
        };
        return missing == null ? null : "未探测到 " + missing + "，请检查 Calico 安装状态并刷新集群能力";
    }
}
