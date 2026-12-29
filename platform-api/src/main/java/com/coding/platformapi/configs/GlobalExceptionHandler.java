package com.coding.platformapi.configs;


import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.exception.RequestParameterErrors;
import com.coding.common.models.system.ResponseData;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.AuthenticationException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 全局异常处理器（与 k8s-server 保持一致的响应结构）
 */
@Slf4j
@Order(0)
@ControllerAdvice
public class GlobalExceptionHandler {

    public static final String ERROR_STRING = "业务异常类型={}，业务码={}";

    /** 将业务异常转换为接口错误响应。 */
    @ResponseBody
    @ExceptionHandler(value = CloudPlatformException.class)
    public ResponseData<String> handleCloudPlatformException(CloudPlatformException exception){
        log.error(ERROR_STRING, exception.getClass().getName(), exception.getCode());
        return new ResponseData<>(exception.getCode(),exception.getMsg(),null);
    }

    /**
     * JWT 缺失/无效 → 未登录（前端据此跳转登录）
     */
    @ResponseBody
    @ExceptionHandler(value = AuthenticationException.class)
    public ResponseData<String> handleAuthenticationException(AuthenticationException exception){
        log.info("认证失败，异常类型={}", exception.getClass().getSimpleName());
        return new ResponseData<>(EnumResponseType.USER_UN_LOGIN.getCode(),null);
    }

    /**
     * 其他异常处理
     */
    @ResponseBody
    @ExceptionHandler(value = Exception.class)
    public ResponseData<String> handleOtherError(Exception exception){
        log.error("未处理的服务异常", FailureDiagnostics.diagnostic(exception));
        return new ResponseData<>(EnumResponseType.ERROR.getCode(),null);
    }

    /**
     * 请求体为空或解析失败时统一返回格式错误，避免将输入值和解析细节暴露给调用方。
     *
     * @param exception 请求体读取异常，可能没有底层原因
     * @return 错误码为 1003 的固定提示，业务数据为空
     */
    @ResponseBody
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseData<String> handleInvalidFormatException(HttpMessageNotReadableException exception) {
        // 解析异常的消息可能包含请求内容，只记录原因类型。
        log.warn("请求体读取失败，原因类型={}", exception.getMostSpecificCause().getClass().getSimpleName());
        return new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL, null);
    }

    /***
     * 参数异常 -- ConstraintViolationException()
     */
    @ExceptionHandler(value = {ConstraintViolationException.class})
    @ResponseBody
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseData<String> urlParametersExceptionHandle(ConstraintViolationException e) {
        log.error("请求路径参数校验失败", FailureDiagnostics.diagnostic(e));
        List<String> errorMsg = e.getConstraintViolations()
                .stream().map(constraintViolation -> constraintViolation.getPropertyPath() + constraintViolation.getMessage()).collect(Collectors.toList());
        ResponseData<String> responseData = new ResponseData<>();
        responseData.setCode(EnumResponseType.BEAN_VALIDATION_EXCEPTION.getCode());
        responseData.setMsg(String.join(",",errorMsg));
        return responseData;
    }

    /** 同时接收普通绑定错误和子类 MethodArgumentNotValidException 的字段校验错误。 */
    @ExceptionHandler(BindException.class)
    @ResponseBody
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseData<String> bodyExceptionHandle(BindException error) {
        log.error("请求字段校验失败", FailureDiagnostics.diagnostic(error));
        return RequestParameterErrors.binding(error);
    }

    /** 缺少必填请求参数时返回 1005，避免落入通用服务异常。 */
    @ExceptionHandler(MissingServletRequestParameterException.class)
    @ResponseBody
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseData<String> missingParameter(MissingServletRequestParameterException error) {
        return RequestParameterErrors.missing(error);
    }

    /** 查询参数或路径参数无法转换时只提示参数名。 */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    @ResponseBody
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseData<String> invalidParameterType(MethodArgumentTypeMismatchException error) {
        return RequestParameterErrors.typeMismatch(error);
    }
}
