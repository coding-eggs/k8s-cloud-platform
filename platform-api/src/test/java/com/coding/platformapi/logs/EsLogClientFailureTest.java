package com.coding.platformapi.logs;

import com.coding.common.exception.CloudPlatformException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.io.IOException;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 日志服务连接失败不能将配置、异常链和原查询记录到另一个日志渠道。 */
@ExtendWith(OutputCaptureExtension.class)
class EsLogClientFailureTest {
    @Test
    void queryUnavailableOmitsConfiguredHostsAndNestedCause(CapturedOutput output) {
        EsLogClient client = new EsLogClient((path, body) -> {
            IOException failure = new IOException("private-address", new IllegalStateException("private-cause"));
            failure.addSuppressed(new IOException("private-suppressed"));
            throw failure;
        });
        assertThatThrownBy(() -> client.search("private-index", Map.of("query", "private-query")))
                .isInstanceOfSatisfying(CloudPlatformException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(5000);
                    assertThat(failure.getMsg()).contains("日志").doesNotContain("private-", "spring.elasticsearch");
                });
        assertThat(output.getAll()).contains("IOException").doesNotContain("private-");
    }
}
