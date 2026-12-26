package com.coding.k8sserver.configs;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.controllers.cluster.GpuQuotaController;
import com.coding.k8sserver.services.GpuQuotaManagement;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.MediaType;
import org.springframework.test.json.JsonCompareMode;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 验证请求体解析失败使用固定提示，集群侧 403 保留管理员排查所需的信息。
 *
 * <p>集群侧异常原先落进 {@code handleOtherError}，返回 code=5000 / msg="服务端异常"，前端只能显示这四个字。
 * 2026-10-17 报的「租户身份打开任何 CRD 页都失败」就是这个形态 —— 缺的规则名、apiGroup、SA 全在
 * {@link KubernetesClientException#getMessage()} 里，但一个字都没透出来，用户与运维都无从下手。
 */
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
        // 集群原文要带上：apiGroup / resource / SA 全在里面，正是排障要看的那几个词
        assertThat(resp.getMsg())
                .contains("RBAC 模板")
                .contains("monitoring.coreos.com")
                .contains("servicemonitors");
    }

    @Test
    void admissionRejectionsPreserveTheCauseWithoutSuggestingRbacChanges() {
        for (String detail : new String[]{
                "pods \"api\" is forbidden: exceeded quota: team, requested: pods=1",
                "pods \"api\" is forbidden: violates PodSecurity \"restricted:latest\"",
                "admission webhook \"policy.example.com\" denied the request: untrusted image",
                "ValidatingAdmissionPolicy 'check' with binding 'prod' denied request: missing label"
        }) {
            Status status = new StatusBuilder().withMessage(detail).build();
            ResponseData<String> response = handler.handleKubernetesClientException(
                    new KubernetesClientException("Failure executing: POST", 403, status));

            assertThat(response.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
            assertThat(response.getMsg()).contains(detail).doesNotContain("RBAC", "Failure executing");
        }
    }

    /**
     * 非 403 也要把集群的原话交回去。
     *
     * <p>以前这类异常整条交给 {@code handleOtherError}，响应 msg 只剩「服务端异常」——
     * 2026-10-31「更新 Service 的端口」就撞在这个形态上（apiserver 说
     * {@code duplicate nodePort: {TCP 25358}}，界面一个字都没透出来，只能翻服务端日志）。
     *
     * <p>也不套 RBAC 措辞：404/409/422/500 的成因五花八门，硬说「检查 RBAC 模板」会把排障引到错的方向。
     */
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

    /** 没有 status 的构造（客户端侧异常）：退回 e.getMessage()，同样不能回到「服务端异常」。 */
    @Test
    void clusterErrorsWithoutAStatusStillCarryTheirOwnMessage() {
        ResponseData<String> resp = handler.handleKubernetesClientException(
                new KubernetesClientException("boom", 404, null));

        assertThat(resp.getMsg()).contains("boom");
    }
}
