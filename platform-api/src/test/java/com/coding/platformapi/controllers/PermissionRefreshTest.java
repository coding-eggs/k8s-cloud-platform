package com.coding.platformapi.controllers;

import com.coding.data.models.auth.PlatformPermission;
import com.coding.platformapi.models.PermissionCreated;
import com.coding.platformapi.models.PermissionPointRequest;
import com.coding.platformapi.services.PermissionService;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static com.coding.platformapi.models.PermissionRefresh.NOTIFIED;
import static com.coding.platformapi.models.PermissionRefresh.NOT_REQUIRED;
import static com.coding.platformapi.models.PermissionRefresh.PENDING;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证权限接口的响应结构和异常传播，通知时机由权限写入事务测试覆盖。 */
class PermissionRefreshTest {
    private final PermissionService service = mock();
    private final PermissionController controller = new PermissionController(service);

    @Test
    void apiMutationPreservesTheCreatedRowAndRefreshStatus() {
        PermissionPointRequest request = new PermissionPointRequest();
        PlatformPermission row = new PlatformPermission();
        row.setId("p");
        row.setDomain("API");
        when(service.create(request)).thenReturn(new PermissionCreated(row, NOTIFIED));
        PermissionCreated result = controller.create(request).getData();
        JsonNode json = JsonMapper.builder().build().valueToTree(result);
        assertThat(json.path("id").asString()).isEqualTo("p");
        assertThat(json.has("permission")).isFalse();
        assertThat(json.path("refresh").asString()).isEqualTo("NOTIFIED");
    }

    @Test
    void nonApiChangeAndFailedWriteStayDistinct() {
        PermissionPointRequest request = new PermissionPointRequest();
        when(service.update(request)).thenReturn(NOT_REQUIRED).thenThrow(new IllegalStateException("rollback"));
        assertThat(controller.update(request).getData()).isEqualTo(NOT_REQUIRED);
        assertThatThrownBy(() -> controller.update(request)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void manualRefreshPreservesPendingAndNotifiedResults() {
        when(service.reload()).thenReturn(PENDING, PENDING, NOTIFIED);
        assertThat(controller.reload().getData()).isEqualTo(PENDING);
        assertThat(controller.reload().getData()).isEqualTo(PENDING);
        assertThat(controller.reload().getData()).isEqualTo(NOTIFIED);
        verify(service, times(3)).reload();
    }
}
