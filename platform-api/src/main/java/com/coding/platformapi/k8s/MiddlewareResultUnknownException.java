package com.coding.platformapi.k8s;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;

/** 中间件写入没有明确回执，调用方必须保留实例及数据以便核对。 */
public final class MiddlewareResultUnknownException extends CloudPlatformException {

    public MiddlewareResultUnknownException() {
        super(EnumResponseType.ERROR, "无法确认中间件操作结果，请先核对实例状态");
    }
}
