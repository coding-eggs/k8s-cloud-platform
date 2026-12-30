package com.coding.common.models.k8s.dto;

/** 集群组件的操作编码。枚举名称与接口和操作记录中的字符串一致。 */
public enum ComponentAction {
    /** 按当前配方安装组件。 */
    INSTALL,
    /** 按目标版本升级，页面编辑也通过此操作重新应用配置。 */
    UPGRADE,
    /** 普通组件兼容的编辑请求，保留其独立的操作记录。 */
    EDIT,
    /** 仅在平台记录复用的外部 GPU 能力，不下发执行面。 */
    REUSE,
    /** 卸载配方明确支持的组件。 */
    UNINSTALL;

    /**
     * 严格匹配协议编码，缺省值由各入口按各自的请求契约处理。
     *
     * @param code 原始操作编码，不转换大小写或去掉空白
     * @return 对应操作，缺失或未知时返回 {@code null}
     */
    public static ComponentAction fromCode(String code) {
        for (ComponentAction action : values()) {
            if (action.name().equals(code)) {
                return action;
            }
        }
        return null;
    }
}
