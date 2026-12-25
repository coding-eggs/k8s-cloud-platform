package com.coding.common.models.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import java.math.BigDecimal;
import java.util.Map;

/**
 * Persist only the requested model and per-replica count. Resolve placement at release time.
 *
 * @param specId 请求的 GPU 规格标识
 * @param cards 每个副本申请的 GPU 卡数
 * @param releaseFirst 是否采用先释放再分配的策略
 */
public record AppGpuRequest(String specId, int cards, boolean releaseFirst) {
    /** 从原始应用配置提取 GPU 请求。 */
    public static AppGpuRequest from(Map<String, Object> params) {
        Object id = params.get("gpuSpecId");
        Object count = params.get("gpuCards");
        Object strategy = params.get("gpuUpdateStrategy");
        if (id == null && count == null && strategy == null) {
            return null;
        }
        if (strategy != null && !"RollingUpdate".equals(strategy) && !"ReleaseFirst".equals(strategy)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "GPU 更新策略无效");
        }
        if (!(id instanceof String spec) || spec.length() > 63 || !spec.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?")) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "主容器请选择整卡 GPU 规格");
        }
        if (count instanceof Number number) {
            try {
                int cards = new BigDecimal(number.toString()).intValueExact();
                if (cards > 0) {
                    return new AppGpuRequest(spec, cards, "ReleaseFirst".equals(strategy));
                }
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Fractions and overflow must never round down to an allowed request.
            }
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "主容器每副本 GPU 张数必须为正整数");
    }
}
