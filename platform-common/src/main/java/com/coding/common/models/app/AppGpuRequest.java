package com.coding.common.models.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import java.math.BigDecimal;
import java.util.Map;

/** Persist only the requested model and per-replica count. Resolve placement at release time. */
public record AppGpuRequest(String specId, int cards) {
    public static AppGpuRequest from(Map<String, Object> params) {
        Object id = params.get("gpuSpecId");
        Object count = params.get("gpuCards");
        if (id == null && count == null) return null;
        if (!(id instanceof String spec) || spec.length() > 63 || !spec.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?"))
            throw new CloudPlatformException(EnumResponseType.ERROR, "主容器请选择整卡 GPU 规格");
        if (count instanceof Number number) {
            try {
                int cards = new BigDecimal(number.toString()).intValueExact();
                if (cards > 0) return new AppGpuRequest(spec, cards);
            } catch (ArithmeticException | NumberFormatException ignored) {
                // Fractions and overflow must never round down to an allowed request.
            }
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "主容器每副本 GPU 张数必须为正整数");
    }
}
