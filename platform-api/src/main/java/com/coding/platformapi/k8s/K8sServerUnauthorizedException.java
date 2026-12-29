package com.coding.platformapi.k8s;

import com.coding.common.exception.CloudPlatformException;

/**
 * k8s-server 返回了 HTTP 401。
 *
 * <p>为什么要单独一个类型：401 的信封里业务码是 4003（不是 401），空 body 时则退化成通用错误码；
 * 按执行面的 HTTP 状态识别认证失败。缺少集群配置等业务异常不触发重新认证。
 * 继承 {@link CloudPlatformException}，既有调用方与全局异常处理不受影响。
 */
public class K8sServerUnauthorizedException extends CloudPlatformException {

    public K8sServerUnauthorizedException(Integer code, String msg) {
        super(code, msg);
    }
}
