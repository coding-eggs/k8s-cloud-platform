package com.coding.platformapi.controllers;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.data.models.auth.PlatformPermission;
import com.coding.platformapi.models.PermissionPointRequest;
import com.coding.platformapi.services.PermissionService;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import tools.jackson.databind.json.JsonMapper;
import static com.coding.platformapi.controllers.PermissionController.Refresh.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class PermissionRefreshTest {
    private final PermissionService service = mock();
    private final StringRedisTemplate redis = mock();
    private final PermissionController controller = new PermissionController(service, redis);

    @Test void apiMutationPreservesTheCreatedRowAndSignalsAfterSuccess() {
        var request = new PermissionPointRequest();
        var row = new PlatformPermission();
        row.setId("p");
        row.setDomain("API");
        when(service.create(request)).thenReturn(row);
        when(redis.convertAndSend(PermissionRegistry.RELOAD_CHANNEL,"reload")).thenReturn(2L);
        var result = controller.create(request).getData();
        var ordered = inOrder(service, redis);
        ordered.verify(service).create(request);
        ordered.verify(redis).convertAndSend(PermissionRegistry.RELOAD_CHANNEL,"reload");
        var json = JsonMapper.builder().build().valueToTree(result);
        assertThat(json.path("id").asString()).isEqualTo("p");
        assertThat(json.path("refresh").asString()).isEqualTo("NOTIFIED");
    }

    @Test void nonApiChangeAndFailedWriteNeverPublish() {
        var request = new PermissionPointRequest();
        when(service.update(request)).thenReturn(false).thenThrow(new IllegalStateException("rollback"));
        assertThat(controller.update(request).getData()).isEqualTo(NOT_REQUIRED);
        assertThatThrownBy(() -> controller.update(request)).isInstanceOf(IllegalStateException.class);
        verifyNoInteractions(redis);
    }

    @Test void manualRefreshReportsNoSubscribersAndRedisFailure() {
        when(redis.convertAndSend(PermissionRegistry.RELOAD_CHANNEL,"reload"))
                .thenReturn(0L).thenThrow(new IllegalStateException("offline")).thenReturn(1L);
        assertThat(controller.reload().getData()).isEqualTo(PENDING);
        assertThat(controller.reload().getData()).isEqualTo(PENDING);
        assertThat(controller.reload().getData()).isEqualTo(NOTIFIED);
        verify(service, times(3)).reload();
    }
}
