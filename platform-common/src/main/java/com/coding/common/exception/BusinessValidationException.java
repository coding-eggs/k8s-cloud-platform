package com.coding.common.exception;

import java.io.Serial;

/**
 * 由平台校验规则生成、可直接提示用户的参数错误。
 * 保持原有 IllegalArgumentException 捕获契约。禁止传入解析器、客户端或其他外部错误原文。
 */
public final class BusinessValidationException extends IllegalArgumentException {

    @Serial
    private static final long serialVersionUID = 1L;

    public BusinessValidationException(String message) {
        super(message);
    }
}
