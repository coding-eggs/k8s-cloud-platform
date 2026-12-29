package com.coding.auth.config;

import com.coding.auth.controller.AuthorizationConsentController;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.system.ResponseData;
import jakarta.validation.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.security.oauth2.server.authorization.OAuth2AuthorizationConsentService;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 认证端保留原有业务和校验响应，日志不记录消息、绑定值或异常链。 */
@ExtendWith(OutputCaptureExtension.class)
class AuthFailureLoggingTest {
    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    @Test
    void businessAndUnexpectedFailuresKeepOnlyDiagnosticInformation(CapturedOutput output) {
        CloudPlatformException business = new CloudPlatformException(1005, "r12-private-hint");
        assertThat(handler.handleMovieException(business).getMsg()).isEqualTo("r12-private-hint");
        IllegalStateException unexpected = new IllegalStateException("r12-private-input",
                new IllegalArgumentException("r12-private-cause"));
        unexpected.addSuppressed(new IllegalStateException("r12-private-suppressed"));
        assertThat(handler.handleOtherError(unexpected).getCode()).isEqualTo(5000);
        assertThat(output.getAll()).contains("1005", "IllegalStateException").doesNotContain("r12-private");
        assertThat(unexpected.getCause().getMessage()).isEqualTo("r12-private-cause");
    }

    @Test
    void rejectedValuesDoNotReachLogs(CapturedOutput output) {
        BindException error = new BindException(new Object(), "form");
        error.addError(new FieldError("form", "password", "r12-private-value", true, null, null, "格式错误"));
        ResponseData<String> result = handler.bodyExceptionHandle(error);
        assertThat(result.getCode()).isEqualTo(1005);
        assertThat(result.getMsg()).isEqualTo("字段格式不正确【password】");
        handler.urlParametersExceptionHandle(new ConstraintViolationException("r12-private-constraint", Set.of()));
        assertThat(output.getAll()).contains("BindException", "ConstraintViolationException").doesNotContain("r12-private");
    }

    /** 授权确认页缺少必填范围时，只返回缺失字段名，不回显已提交的其他参数。 */
    @Test
    void missingScopeIsAClientError(CapturedOutput output) throws Exception {
        RegisteredClientRepository clients = mock(RegisteredClientRepository.class);
        OAuth2AuthorizationConsentService consent = mock(OAuth2AuthorizationConsentService.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new AuthorizationConsentController(clients, consent))
                .setControllerAdvice(handler).build();

        mvc.perform(get("/oauth2/consent").param("client_id", "r14-private-client").param("state", "r14-private-state"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(1005))
                .andExpect(jsonPath("$.msg").value("缺少必填参数【scope】"))
                .andExpect(jsonPath("$.data").value(nullValue()));

        verifyNoInteractions(clients, consent);
        assertThat(output.getAll()).doesNotContain("r14-private");
    }
}
