package com.coding.k8sserver.configs;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.controllers.calico.CalicoIpamAdminController;
import com.coding.k8sserver.controllers.cluster.GpuQuotaController;
import com.coding.k8sserver.services.GpuQuotaManagement;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import jakarta.validation.ConstraintViolationException;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.validation.BindException;
import org.springframework.validation.FieldError;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证请求体解析失败使用固定提示，集群侧 403 保留管理员排查所需的信息。
 *
 * <p>集群侧异常原先落进 {@code handleOtherError}，返回 code=5000 / msg="服务端异常"，前端只能显示这四个字。
 * 2026-10-17 报的「租户身份打开任何 CRD 页都失败」就是这个形态 —— 缺的规则名、apiGroup、SA 全在
 * {@link KubernetesClientException#getMessage()} 里，但一个字都没透出来，用户与运维都无从下手。
 */
@ExtendWith(OutputCaptureExtension.class)
class GlobalExceptionHandlerTest {

    private final GlobalExceptionHandler handler = new GlobalExceptionHandler();

    /** 通过实际请求绑定覆盖字段类型错误、JSON 语法错误和缺失请求体（无底层异常）。 */
    @ParameterizedTest
    @CsvSource(textBlock = """
            '', 400
            '{"revision":', 400
            '{"revision":"private-input"}', 200
            """)
    void unreadableRequestBodyReturnsOnlyTheFixedFormatError(String body, int expectedStatus) throws Exception {
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        GpuQuotaManagement management = mock(GpuQuotaManagement.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new GpuQuotaController(access, management))
                .setControllerAdvice(handler).build();

        mvc.perform(post("/components/gpu-quotas/apply").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().is(expectedStatus))
                .andExpect(content().json("""
                        {"code":1003,"msg":"请求体格式不正确，请检查后重试","data":null}
                        """, JsonCompareMode.STRICT));
        verifyNoInteractions(access, management);
    }

    /** 真实的 403 原文形态（kubectl/apiserver 就是这么写的），照抄一份当输入。 */
    private static KubernetesClientException forbidden(String group, String resource) {
        return new KubernetesClientException(
                resource + "." + group + " is forbidden: User "
                        + "\"system:serviceaccount:platform-system:tn-default\" cannot list resource \""
                        + resource + "\" in API group \"" + group + "\" in the namespace \"default\"",
                403, null);
    }

    @Test
    void forbiddenFromClusterBecomesAnActionableRbacMessage() {
        ResponseData<String> resp = handler.handleKubernetesClientException(
                forbidden("monitoring.coreos.com", "servicemonitors"));

        assertThat(resp.getCode()).isEqualTo(EnumResponseType.K8S_RBAC_FORBIDDEN.getCode());
        // 管理员需要据此定位 RBAC 规则。
        assertThat(resp.getMsg())
                .contains("RBAC 模板")
                .contains("monitoring.coreos.com")
                .contains("servicemonitors");
    }

    /** 保留拒绝类型，不把配额、准入限制误报为 RBAC，也不回显自定义策略输出。 */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            pods "api" is forbidden: exceeded quota: team, requested: pods=1 | 配额
            pods "api" is forbidden: violates PodSecurity "restricted:latest" | PodSecurity
            admission webhook "policy.example.com" denied the request: untrusted image | webhook
            ValidatingAdmissionPolicy 'check' with binding 'prod' denied request: missing label | ValidatingAdmissionPolicy
            """)
    void admissionRejectionsPreserveTheCauseWithoutSuggestingRbacChanges(String detail, String hint,
                                                                        CapturedOutput output) {
        Status status = new StatusBuilder().withMessage(detail + " private-status").build();
        ResponseData<String> response = handler.handleKubernetesClientException(
                new KubernetesClientException("Failure executing: POST", 403, status));

        assertThat(response.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
        assertThat(response.getMsg()).contains(hint).doesNotContain("RBAC", "Failure executing", "private-");
        assertThat(output.getAll()).doesNotContain("private-");
    }

    /** 端口冲突保留协议和端口号，方便用户直接修改对应字段。 */
    @Test
    void otherClusterErrorsSurfaceTheApiserverMessage() {
        Status status = new StatusBuilder().withMessage("duplicate nodePort: {TCP 25358}").build();
        KubernetesClientException e = new KubernetesClientException(
                "Failure executing: PATCH at: https://10.0.0.1:6443/api/v1/namespaces/platform-system/services/x",
                500, status);

        ResponseData<String> resp = handler.handleKubernetesClientException(e);

        assertThat(resp.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
        // 取的是 status.message（一句原因），不是整段 "Failure executing: PATCH at: ..."
        assertThat(resp.getMsg())
                .contains("duplicate nodePort: {TCP 25358}")
                .doesNotContain("Failure executing")
                // 不能被误标成权限问题
                .doesNotContain("RBAC");
    }

    /** 客户端异常中的 URL 和请求体不能回传或记入日志。 */
    @Test
    void clientErrorWithoutStatusExposesOnlyHttpCode(CapturedOutput output) {
        ResponseData<String> resp = handler.handleKubernetesClientException(
                new KubernetesClientException("private-address\nprivate-input", 404, null));

        assertThat(resp.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
        assertThat(resp.getMsg()).contains("404").doesNotContain("private-");
        assertThat(output.getAll()).doesNotContain("private-");
    }

    /** 非业务异常和业务异常记录诊断信息时均不输出消息或嵌套原因。 */
    @Test
    void handlersNeverLogTheOriginalFailure(CapturedOutput output) {
        handler.handleOtherError(new IllegalStateException("private-body"));
        handler.handleMovieException(new CloudPlatformException(5000, "private-hint"));
        assertThat(output.getAll()).contains("IllegalStateException", "5000").doesNotContain("private-");
    }

    /** API Server 的 Status 也可能原样包含资源内容。未知错误只暴露状态码。 */
    @ParameterizedTest
    @ValueSource(ints = {400, 403, 422, 500})
    void unknownStatusDoesNotEchoResourceContent(int code, CapturedOutput output) {
        Status status = new StatusBuilder().withMessage("rejected private-manifest").build();
        ResponseData<String> result = handler.handleKubernetesClientException(
                new KubernetesClientException("private-url", code, status));
        assertThat(result.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
        assertThat(result.getMsg()).contains(String.valueOf(code)).doesNotContain("private-", "RBAC");
        assertThat(output.getAll()).doesNotContain("private-");
    }

    /** 普通绑定失败也要指出字段，日志不记录被拒绝的值和异常原文。 */
    @Test
    void validationFailuresDoNotLogInput(CapturedOutput output) {
        BindException error = new BindException(new Object(), "form");
        error.addError(new FieldError("form", "token", "private-value", true, null, null, "格式错误"));
        assertThat(handler.bodyExceptionHandle(error).getMsg()).isEqualTo("字段格式不正确【token】");
        handler.urlParametersExceptionHandle(new ConstraintViolationException("private-constraint", Set.of()));
        assertThat(output.getAll()).contains("BindException", "ConstraintViolationException").doesNotContain("private-");
    }

    /** 缺失集群或分页参数转换失败时，不访问集群，也不暴露提交值。 */
    @ParameterizedTest
    @CsvSource({"true, 参数格式不正确【offset】", "false, 缺少必填参数【clusterId】"})
    void calicoParametersFailBeforeClusterAccess(boolean withCluster, String message, CapturedOutput output)
            throws Exception {
        KubernetesOperationsFactory operations = mock(KubernetesOperationsFactory.class);
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new CalicoIpamAdminController(operations, access))
                .setControllerAdvice(handler).build();

        MockHttpServletRequestBuilder request = get("/calico/ipam/next-free-blocks").param("poolName", "pool");
        if (withCluster) {
            request.param("clusterId", "test").param("offset", "r14-private-offset");
        }
        mvc.perform(request).andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(1005))
                .andExpect(jsonPath("$.msg").value(message)).andExpect(jsonPath("$.data").value(nullValue()));

        verifyNoInteractions(operations, access);
        assertThat(output.getAll()).doesNotContain("r14-private");
    }
}
