package com.coding.platformapi.k8s;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

/** 中间件写入没有明确回执，调用方必须保留实例及数据以便核对。 */
public final class MiddlewareResultUnknownException extends CloudPlatformException {

    /** 标记中间件写入结果尚未确认。调用方应保留实例和数据供核对，不能据此判定写入失败并清理资源。 */
    public MiddlewareResultUnknownException() {
        super(EnumResponseType.ERROR, "无法确认中间件操作结果，请先核对实例状态");
    }
}
