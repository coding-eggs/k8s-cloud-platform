package com.coding.auth.config;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.exception.RequestParameterErrors;
import com.coding.common.models.system.ResponseData;
import jakarta.validation.ConstraintViolationException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.validation.BindException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.ResponseBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.exc.InvalidFormatException;

import java.util.List;
import java.util.stream.Collectors;

/**
 * 统一处理认证服务的业务异常、请求体读取失败、参数绑定和校验错误。
 *
 * @author myk
 */
@Slf4j
@Order(0)
@ControllerAdvice
public class GlobalExceptionHandler {

    public static final String ERROR_STRING = "业务异常类型={}，业务码={}";

    /** 将捕获的异常转换为接口错误响应。 */
    @ResponseBody
    @ExceptionHandler(value = CloudPlatformException.class)
    public ResponseData<String> handleMovieException(CloudPlatformException movieException){
        log.error(ERROR_STRING, movieException.getClass().getName(), movieException.getCode());
        return new ResponseData<>(movieException.getCode(),movieException.getMsg(),null);
    }





//    @ExceptionHandler(NoResourceFoundException.class)
//    public ResponseEntity<String> handleNoResourceFound(NoResourceFoundException ex) {
//        return ResponseEntity.status(HttpStatus.NOT_FOUND)
//                .body("Resource not found: " + ex.getResourcePath());
//    }

    /**
     * 其他异常处理
     * @param exception 其他异常
     * @return 同意返回错误结果
     */
    @ResponseBody
    @ExceptionHandler(value = Exception.class)
    public ResponseData<String> handleOtherError(Exception exception){
        log.error("未处理的认证服务异常", FailureDiagnostics.diagnostic(exception));
        return new ResponseData<>(EnumResponseType.ERROR.getCode(),null);
    }



    /**
     * 请求体为空或解析失败时统一返回格式错误，避免将输入值和解析细节暴露给调用方。
     *
     * @param exception 请求体读取异常，可能没有底层原因
     * @return 字段格式转换失败沿用 HTTP 200，其他读取失败沿用 HTTP 400，业务码均为 1003
     */
    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<ResponseData<String>> handleInvalidFormatException(HttpMessageNotReadableException exception) {
        // 解析异常的消息可能包含请求内容，只记录原因类型。
        log.warn("请求体读取失败，原因类型={}", exception.getMostSpecificCause().getClass().getSimpleName());
        HttpStatus status = exception.getCause() instanceof InvalidFormatException
                ? HttpStatus.OK : HttpStatus.BAD_REQUEST;
        return ResponseEntity.status(status).body(new ResponseData<>(EnumResponseType.INVALID_FORMAT_FAIL, null));
    }


    /***
     * 参数异常 -- ConstraintViolationException()
     * 用于处理类似http://localhost:8080/user/getUser?age=30&name=yoyo请求中age和name的校验引发的异常
     */
    @ExceptionHandler(value = {ConstraintViolationException.class})
    @ResponseBody
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public ResponseData<String> urlParametersExceptionHandle(ConstraintViolationException e) {
        log.error("请求路径参数校验失败", FailureDiagnostics.diagnostic(e));
        //收集所有错误信息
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
