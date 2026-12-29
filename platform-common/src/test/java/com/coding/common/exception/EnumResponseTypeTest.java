package com.coding.common.exception;

import com.coding.common.models.system.ResponseData;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证业务响应码的唯一性。 */
class EnumResponseTypeTest {

    @Test
    void everyResponseCodeIdentifiesOneMessage() {
        assertThat(Arrays.stream(EnumResponseType.values())
                .map(EnumResponseType::getCode)
                .toList()).doesNotHaveDuplicates();
    }

    /** 会话过期由前端按 4004 识别，集群配置缺失必须能独立反查到自身的提示。 */
    @Test
    void missingKubeconfigKeepsItsOwnMessageWhenResolvingByCode() {
        ResponseData<Void> response = new ResponseData<>(EnumResponseType.NON_KUBE_CONFIG, null);
        assertThat(response.getMsg()).isEqualTo("kube config 不存在");
        assertThat(response.getCode()).isNotEqualTo(4004);

        response.setCode(4004);
        assertThat(EnumResponseType.USER_SESSION_EXPIRED.getCode()).isEqualTo(4004);
        assertThat(response.getMsg()).isEqualTo("session 过期");
    }
}
