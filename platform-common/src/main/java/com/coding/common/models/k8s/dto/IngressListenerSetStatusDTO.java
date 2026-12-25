package com.coding.common.models.k8s.dto;

import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 命名空间 ListenerSet 的状态窄投影：每个 listener 是否生效、是否冲突及原因。 */
@Data
public class IngressListenerSetStatusDTO {
    private boolean exists;
    private List<Listener> listeners = new ArrayList<>();

    /** 入口监听器的观测状态。 */
    @Data
    public static class Listener {
        private String name;
        private Integer port;
        private String protocol;
        /** 仅当实际监听引用指定的平台证书时，返回该 TLS Secret 的名称 */
        private String tlsSecret;
        private String hostname;
        private boolean programmed;
        private boolean conflicted;
        /** 不生效时的原因（优先报告冲突、引用失败，再报告接收或下发失败） */
        private String reason;
        private String message;
    }
}
