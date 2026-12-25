package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.GpuValidationView.Query;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.services.GpuValidationWorker;
import org.junit.jupiter.api.Test;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 验证验收历史、重新测试和日志接口的访问范围。 */
class GpuValidationAccessTest {
    @Test void listHistoryRetestAndLogsAreRestrictedToTheAuthorizedCluster() {
        ResourceAccessResolver access = mock(ResourceAccessResolver.class);
        GpuValidationWorker worker = mock(GpuValidationWorker.class);
        GpuValidationController controller = new GpuValidationController(access,worker);
        Query q = new Query("other","group","id");
        doThrow(new IllegalStateException("denied")).when(access).assertClusterAccess("other");
        assertThat(controller.accessBoundary()).isEqualTo(AccessBoundary.PLATFORM);
        assertThatThrownBy(() -> controller.list(q)).hasMessage("denied");
        assertThatThrownBy(() -> controller.retest(q)).hasMessage("denied");
        assertThatThrownBy(() -> controller.log(q)).hasMessage("denied");
        verifyNoInteractions(worker);
    }

    @Test void bothDatabaseInstallationsBindTheThreeEndpointsToClusterManagement() throws Exception {
        for (String file : List.of("install.sql","migration/V2026_12_10_6__gpu_validation.sql")) {
            String sql = Files.readString(Path.of("../platform-data/src/main/resources/db",file));
            for (String suffix : List.of("","/retest","/log")) {
                assertThat(sql).contains("'/cluster/gpu-validations" + suffix + "','POST','platform:cluster:manage'");
            }
            for (String id : List.of("list","retest","log")) {
                assertThat(sql).contains("'builtin_role_admin','perm_gpu_val_" + id + "'");
            }
        }
    }
}
