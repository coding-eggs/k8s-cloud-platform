package com.coding.platformapi.configs;

import com.coding.platformapi.controllers.AuditController;
import com.coding.platformapi.services.AuditService;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 通过真实的整数参数绑定验证请求体解析失败时的全局响应。 */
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
}
