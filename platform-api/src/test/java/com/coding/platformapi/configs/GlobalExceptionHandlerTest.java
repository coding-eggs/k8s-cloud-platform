package com.coding.platformapi.configs;

import com.coding.common.exception.CloudPlatformException;
import com.coding.platformapi.controllers.AlertController;
import com.coding.platformapi.controllers.AuditController;
import com.coding.platformapi.controllers.CalicoController;
import com.coding.platformapi.controllers.NamespaceRequestController;
import com.coding.platformapi.metrics.ExpansionUsageService;
import com.coding.platformapi.services.AlertService;
import com.coding.platformapi.services.AuditService;
import com.coding.platformapi.services.CalicoService;
import com.coding.platformapi.services.NamespaceRequestService;
import jakarta.validation.ConstraintViolationException;
import jakarta.validation.Valid;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultMatcher;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;
import org.springframework.validation.ObjectError;
import org.springframework.validation.Validator;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证请求体读取、字段绑定及查询与路径参数转换失败时的响应和日志。 */
@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    /** 空请求体、截断的 JSON 和类型错误都不能让用户输入进入错误提示或处理器日志。 */
    @ParameterizedTest
    @EmptySource
    @ValueSource(strings = {"{\"limit\":", "{\"limit\":\"invalid-limit-marker\"}"})
    void unreadableBodyReturnsFixedMessage(String body, CapturedOutput output) throws Exception {
        AuditService service = mock(AuditService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuditController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(post("/audit/list").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(1003))
                .andExpect(jsonPath("$.msg").value("请求体格式不正确，请检查后重试"))
                .andExpect(jsonPath("$.data").value(nullValue()));

        verifyNoInteractions(service);
        assertThat(output.getAll()).doesNotContain("invalid-limit-marker");
    }

    /** 业务提示仍交给调用方。技术异常只记录诊断位置，原消息和异常链均不能进入日志。 */
    @Test
    void unexpectedErrorsAndBusinessHintsAreNotWrittenToLogs(CapturedOutput output) {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        IllegalStateException error = new IllegalStateException("private-config", new Exception("private-url"));
        error.addSuppressed(new IllegalStateException("private-sql"));
        handler.handleOtherError(error);
        assertThat(handler.handleCloudPlatformException(new CloudPlatformException(1005, "private-hint"))
                .getMsg()).isEqualTo("private-hint");
        assertThat(output.getAll()).contains("IllegalStateException", "1005").doesNotContain("private-");
        assertThat(error.getCause().getMessage()).isEqualTo("private-url");
        assertThat(error.getSuppressed()).hasSize(1);
    }

    /** 校验失败仍向调用方提供字段提示，日志不记录被拒绝的值和异常原文。 */
    @Test
    void validationFailuresDoNotLogInput(CapturedOutput output) {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        BindException error = new BindException(new Object(), "form");
        error.addError(new FieldError("form", "token", "private-value", true, null, null, "格式错误"));
        assertThat(handler.bodyExceptionHandle(error).getMsg()).isEqualTo("字段格式不正确【token】");
        handler.urlParametersExceptionHandle(new ConstraintViolationException("private-constraint", Set.of()));
        assertThat(output.getAll()).contains("BindException", "ConstraintViolationException").doesNotContain("private-");
    }

    /** 模拟需要绑定数值的表单，确认真实 MVC 转换异常不会把提交值带回响应。 */
    @RestController
    static class FormController {
        /** @param quantity 表单提交的数量 */
        record Form(int quantity) {}

        @PostMapping("/bind-form")
        String bind(@ModelAttribute Form form) {
            return "unexpected";
        }

        @PostMapping("/validate-json")
        String validate(@Valid @RequestBody Form form) {
            return "unexpected";
        }
    }

    /** JSON 已能读取但字段校验失败时保留业务提示。仅给测试用的 Controller 安装校验器。 */
    @Test
    void validJsonWithRejectedFieldKeepsTheValidationMessage(CapturedOutput output) throws Exception {
        Validator validator = Validator.forType(FormController.Form.class, (form, errors) -> {
            if (form.quantity() < 1) {
                errors.rejectValue("quantity", "min", "数量必须为正数");
            }
        });
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FormController()).setValidator(validator)
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(post("/validate-json").contentType(MediaType.APPLICATION_JSON).content("{\"quantity\":-15}"))
                .andExpectAll(invalidParameter("数量必须为正数【 quantity 】"));

        assertThat(output.getAll()).contains("MethodArgumentNotValidException").doesNotContain("rejected value [-15]");
    }

    @Test
    void formConversionDoesNotEchoInput(CapturedOutput output) throws Exception {
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FormController())
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(post("/bind-form").contentType(MediaType.APPLICATION_FORM_URLENCODED)
                        .param("quantity", "r14-private-form"))
                .andExpectAll(invalidParameter("字段格式不正确【quantity】"));

        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 缺少必填参数和数字转换失败都应在进入业务前返回参数错误。 */
    @ParameterizedTest
    @CsvSource({"true, 参数格式不正确【limit】", "false, 缺少必填参数【poolName】"})
    void queryErrorsAreRejectedBeforeCallingCalico(boolean withPool, String message, CapturedOutput output)
            throws Exception {
        CalicoService calico = mock(CalicoService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CalicoController(calico))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        MockHttpServletRequestBuilder request = get("/calico/ipam/next-free-blocks").param("clusterId", "cluster");
        if (withPool) {
            request.param("poolName", "pool").param("limit", "r14-private-number");
        }
        mvc.perform(request).andExpectAll(invalidParameter(message));

        verifyNoInteractions(calico);
        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 参数成功绑定后触发的约束异常继续返回 1004，缺省分页参数沿用原值。 */
    @Test
    void constraintViolationsRemainSeparateFromBindingFailures(CapturedOutput output) throws Exception {
        CalicoService calico = mock(CalicoService.class);
        when(calico.ipamNextFreeBlocks("cluster", "pool", 0, 20))
                .thenThrow(new ConstraintViolationException("r14-private-constraint", Set.of()));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CalicoController(calico))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(get("/calico/ipam/next-free-blocks").param("clusterId", "cluster").param("poolName", "pool"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(1004))
                .andExpect(jsonPath("$.data").value(nullValue()));

        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 路径参数转换错误不能执行告警删除。 */
    @Test
    void invalidPathVariableDoesNotReachDelete(CapturedOutput output) throws Exception {
        AlertService alerts = mock(AlertService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AlertController(alerts))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(delete("/alert/r14-private-id")).andExpectAll(invalidParameter("参数格式不正确【id】"));

        verifyNoInteractions(alerts);
        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 枚举转换失败不能被本地业务异常处理器拦截并回显原文。 */
    @ParameterizedTest
    @CsvSource({"usage, r14-private-part, 参数格式不正确【part】",
            "review-usage, r14-private-part, 参数格式不正确【part】", "usage, '', 缺少必填参数【part】"})
    void invalidPartNeverReachesTheUsageService(String route, String part, String message, CapturedOutput output)
            throws Exception {
        ExpansionUsageService usage = mock(ExpansionUsageService.class);
        NamespaceRequestService requests = mock(NamespaceRequestService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new NamespaceRequestController(requests, usage))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(post("/namespace-requests/" + route).param("allocationId", "a").param("requestId", "r")
                        .param("part", part))
                .andExpectAll(invalidParameter(message));

        verifyNoInteractions(requests, usage);
        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 布尔参数格式错误时不能使用默认值进入审批队列查询。 */
    @Test
    void invalidBooleanDoesNotUseTheDefault(CapturedOutput output) throws Exception {
        NamespaceRequestService requests = mock(NamespaceRequestService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new NamespaceRequestController(requests, mock(ExpansionUsageService.class)))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(post("/namespace-requests/list").param("pendingOnly", "r14-private-boolean"))
                .andExpectAll(invalidParameter("参数格式不正确【pendingOnly】"));

        verifyNoInteractions(requests);
        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 本地业务校验仍保留原有 HTTP 状态和可公开提示。 */
    @Test
    void validPartStillReachesLocalBusinessValidation() throws Exception {
        ExpansionUsageService usage = mock(ExpansionUsageService.class);
        when(usage.tenant("a", ExpansionUsageService.Part.CURRENT))
                .thenThrow(new IllegalArgumentException("申请状态不允许查询"));
        MockMvc mvc = MockMvcBuilders.standaloneSetup(
                        new NamespaceRequestController(mock(NamespaceRequestService.class), usage))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        mvc.perform(post("/namespace-requests/usage").param("allocationId", "a").param("part", "CURRENT"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(1005))
                .andExpect(jsonPath("$.msg").value("申请状态不允许查询"));
    }

    private static ResultMatcher[] invalidParameter(String text) {
        return new ResultMatcher[]{status().isBadRequest(), jsonPath("$.code").value(1005),
                jsonPath("$.msg").value(text), jsonPath("$.data").value(nullValue())};
    }

    /** 仅有对象错误，或字段没有可展示提示时，保留业务码对应的默认文案。 */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {"   ", "校验失败\nr14-private-detail"})
    void unusableFieldMessagesKeepTheDefault(String message, CapturedOutput output) {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        BindException errors = new BindException(new Object(), "form");
        errors.addError(new ObjectError("form", "r14-private-object"));
        assertThat(handler.bodyExceptionHandle(errors).getMsg()).isEqualTo("实体类参数校验异常");

        errors.addError(new FieldError("form", "name", message));
        assertThat(handler.bodyExceptionHandle(errors).getMsg()).isEqualTo("实体类参数校验异常");
        assertThat(output.getAll()).doesNotContain("r14-private");
    }

    /** 保留业务校验的顺序和原有字段格式。类型转换异常、动态键和插入提示的原值都不返回。 */
    @Test
    void mixedBindingErrorsOnlyExposeUsableFieldHints(CapturedOutput output) {
        GlobalExceptionHandler handler = new GlobalExceptionHandler();
        BindException errors = new BindException(new Object(), "form");
        errors.addError(new FieldError("form", "name", "名称不能为空"));
        errors.addError(new FieldError("form", "items[0].quantity", "r14-private-value", true, null, null,
                "Failed to convert r14-private-value"));
        errors.addError(new FieldError("form", "token", "r14-private-token", false, null, null,
                "无效值 r14-private-token"));
        errors.addError(new FieldError("form", "labels[r14-private-key]", "标签不合法"));
        errors.addError(new FieldError("form", "tags", Set.of("r14-private-tag"), false, null, null,
                "不支持的标签 r14-private-tag"));
        errors.addError(new FieldError("form", "description", "描述过长"));

        assertThat(handler.bodyExceptionHandle(errors).getMsg())
                .isEqualTo("名称不能为空【 name 】,字段格式不正确【items[0].quantity】,描述过长【 description 】");
        assertThat(output.getAll()).doesNotContain("r14-private");
    }
}
