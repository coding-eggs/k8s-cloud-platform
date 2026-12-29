package com.coding.common.exception;

import com.coding.common.models.system.ResponseData;
import lombok.extern.slf4j.Slf4j;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 为 API、AUTH 和执行面生成参数错误响应，避免把绑定异常原文和提交值交给调用方。 */
@Slf4j
public final class RequestParameterErrors {

    private static final EnumResponseType INVALID = EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION;
    // 支持嵌套属性和列表下标。Map 的字符串键可能来自请求，不能直接展示。
    private static final Pattern FIELD_PATH = Pattern.compile(
            "[\\p{L}_][\\p{L}\\p{N}_-]*(?:\\[\\d+\\]|\\.[\\p{L}_][\\p{L}\\p{N}_-]*)*+");

    private RequestParameterErrors() {
    }

    /** 按绑定顺序保留可展示的字段提示。只有对象错误或没有可用提示时沿用 1005 的默认消息。 */
    public static ResponseData<String> binding(BindException error) {
        StringJoiner hints = new StringJoiner(",");
        for (FieldError field : error.getFieldErrors()) {
            // 转换失败的默认消息可能包含提交值，业务校验提示也需要先检查插值。
            String hint = fieldHint(field);
            if (hint != null) {
                hints.add(hint);
            }
        }
        return hints.length() == 0 ? new ResponseData<>(INVALID, null)
                : new ResponseData<>(INVALID.getCode(), hints.toString(), null);
    }

    /** 必填请求参数缺失时只展示接口声明的名称。 */
    public static ResponseData<String> missing(MissingServletRequestParameterException error) {
        log.warn("缺少必填请求参数，异常类型={}", error.getClass().getSimpleName());
        return new ResponseData<>(INVALID.getCode(), "缺少必填参数【" + error.getParameterName() + "】", null);
    }

    /** 查询参数或路径参数转换失败时只展示声明的名称，不读取原值或转换器消息。 */
    public static ResponseData<String> typeMismatch(MethodArgumentTypeMismatchException error) {
        log.warn("请求参数格式不正确，异常类型={}", error.getClass().getSimpleName());
        return new ResponseData<>(INVALID.getCode(), "参数格式不正确【" + error.getName() + "】", null);
    }

    /** 绑定失败只指出字段，普通校验保留原来的业务提示与字段格式。 */
    private static String fieldHint(FieldError error) {
        String field = error.getField();
        if (!FIELD_PATH.matcher(field).matches()) {
            return null;
        }
        if (error.isBindingFailure()) {
            return "字段格式不正确【" + field + "】";
        }
        // 校验器可能在消息中插入提交值，仅保留可以排除原值的单行提示。
        String message = error.getDefaultMessage();
        return canDisplay(message, error.getRejectedValue()) ? message + "【 " + field + " 】" : null;
    }

    /** 复杂对象的格式化结果不确定，不调用其 toString，也不对外展示相关消息。 */
    private static boolean canDisplay(String message, Object rejected) {
        if (message == null || message.isBlank() || message.contains("\n") || message.contains("\r")) {
            return false;
        }
        if (rejected == null) {
            return true;
        }
        if (!(rejected instanceof CharSequence || rejected instanceof Number
                || rejected instanceof Character || rejected instanceof Boolean)) {
            return false;
        }
        String text = rejected.toString();
        return text.isBlank() || !message.contains(text);
    }
}
