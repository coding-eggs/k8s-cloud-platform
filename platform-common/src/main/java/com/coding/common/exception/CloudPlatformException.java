package com.coding.common.exception;

import lombok.Getter;

/** 携带平台响应码和错误消息的业务异常。 */
@Getter
public class CloudPlatformException extends RuntimeException {

    private final Integer code;

    private final String msg;


    public CloudPlatformException(Integer code, String msg, Throwable throwable){
        super(msg,throwable);
        this.code = code;
        this.msg = msg;
    }

    /**
     * 使用响应类型的默认文案作为业务消息和异常消息。
     *
     * @param responseType 提供响应码和默认消息的响应类型
     */
    public CloudPlatformException(EnumResponseType responseType){
        super(responseType.getMsg());
        this.code = responseType.getCode();
        this.msg = responseType.getMsg();
    }
    /**
     * 保留响应类型的错误码，用指定文案同时覆盖业务消息和异常消息。
     *
     * @param responseType 提供错误码的响应类型
     * @param msg 替代默认文案的错误消息
     */
    public CloudPlatformException(EnumResponseType responseType, String msg){
        super(msg);
        this.code = responseType.getCode();
        this.msg = msg;
    }

    /**
     * 透传下游服务（如 k8s-server）返回的错误码与消息
     */
    public CloudPlatformException(Integer code, String msg){
        super(msg);
        this.code = code;
        this.msg = msg;
    }

}
