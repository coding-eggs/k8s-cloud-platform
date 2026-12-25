package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.ArrayList;
import java.util.List;

/** 命名空间 ListenerSet 的状态窄投影：每个 listener 是否生效、是否冲突及原因。 */
@Schema(description = "命名空间内入口监听器集合的生效状态")
@Data
public class IngressListenerSetStatusDTO {
    @Schema(description = "监听器集合是否存在")
    private boolean exists;
    @Schema(description = "各监听器状态")
    private List<Listener> listeners = new ArrayList<>();

    /** 入口监听器的观测状态。 */
    @Data
    @Schema(name = "IngressListenerStatus", description = "单个入口监听器的配置下发与冲突状态")
    public static class Listener {
        @Schema(description = "监听器名称")
        private String name;
        @Schema(description = "监听端口")
        private Integer port;
        @Schema(description = "监听协议")
        private String protocol;
        /** 仅当实际监听引用指定的平台证书时，返回该 TLS Secret 的名称 */
        @Schema(description = "仅当实际监听引用指定的平台证书时，返回该 TLS Secret 的名称")
        private String tlsSecret;
        @Schema(description = "主机名")
        private String hostname;
        @Schema(description = "配置是否已下发")
        private boolean programmed;
        @Schema(description = "是否存在冲突")
        private boolean conflicted;
        /** 不生效时的原因（优先报告冲突、引用失败，再报告接收或下发失败） */
        @Schema(description = "不生效时的原因（优先报告冲突、引用失败，再报告接收或下发失败）")
        private String reason;
        @Schema(description = "状态说明")
        private String message;
    }
}
