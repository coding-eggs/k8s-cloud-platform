package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper.WorkloadClaim;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证期望配置中的工作负载名称冲突。 */
class AppWorkloadNamesTest {
    private final PlatformAppServiceMapper services = mock(PlatformAppServiceMapper.class);

    @Test
    void checksExactNamesInDesiredLiveAndRegisteredWorkloads() {
        Set<String> names = Set.of("shop-prod-api");
        String live = "{\"services\":{\"prod-api\":{}}}";
        for (WorkloadClaim claim : List.of(new WorkloadClaim("shop", "prod-api", null, null),
                new WorkloadClaim("shop", null, live, null),
                new WorkloadClaim(null, null, null, "shop-prod-api"))) {
            when(services.listWorkloadClaims("c", "ns", "target", "shop-prod", names)).thenReturn(List.of(claim));
            assertThatThrownBy(() -> AppWorkloadNames.requireAvailable(services, "c", "ns", "target", "shop-prod", List.of("api")))
                    .hasMessageContaining("shop-prod-api");
        }
    }

    @Test
    void overlappingPrefixesAloneDoNotConflict() {
        when(services.listWorkloadClaims("c", "ns", "target", "shop-prod", Set.of("shop-prod-api")))
                .thenReturn(List.of(new WorkloadClaim("shop", "api", "{\"services\":{\"prod-ui\":{}}}", null)));
        assertThatCode(() -> AppWorkloadNames.requireAvailable(services, "c", "ns", "target", "shop-prod", List.of("api")))
                .doesNotThrowAnyException();
    }
}
