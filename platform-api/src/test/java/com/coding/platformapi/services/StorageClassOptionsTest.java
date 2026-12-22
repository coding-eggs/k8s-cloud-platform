package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.k8s.K8sStorageClassClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class StorageClassOptionsTest {
    private final AuthContext auth = mock(AuthContext.class);
    private final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    private final K8sPipelineClient projected = mock(K8sPipelineClient.class);
    private final K8sClient full = mock(K8sClient.class);
    private final StorageClassService storage = new StorageClassService(full, projected, mock(K8sStorageClassClient.class),
            auth, tenants);

    @Test
    void tenantAndPlatformDelegateCanSelectStorageByNameOnly() {
        var entry = new StorageClassProvisionerDTO();
        entry.setName("nfs-csi");
        entry.setProvisioner("nfs.csi.k8s.io");
        when(projected.storageClassProvisioners("c")).thenReturn(List.of(entry));
        when(tenants.hasNamespaceAccess("t", "c", "movie")).thenReturn(true);
        when(auth.hatTenantId()).thenReturn("t");
        assertThat(storage.options("t", "c", "movie")).containsExactly("nfs-csi");
        when(auth.hatTenantId()).thenReturn(null);
        when(auth.isPlatformSide()).thenReturn(true);
        assertThat(storage.options("t", "c", "movie")).containsExactly("nfs-csi");
        verifyNoInteractions(full);
    }

    @Test
    void noTenantWrongTenantOrInactiveNamespaceCannotLoadOptions() {
        when(tenants.hasNamespaceAccess("other", "c", "movie")).thenReturn(true);
        assertThatThrownBy(() -> storage.options("other", "c", "movie")).isInstanceOf(CloudPlatformException.class);
        when(auth.hatTenantId()).thenReturn("t");
        assertThatThrownBy(() -> storage.options("other", "c", "movie")).isInstanceOf(CloudPlatformException.class);
        assertThatThrownBy(() -> storage.options("t", "c", "retired")).isInstanceOf(CloudPlatformException.class);
        verifyNoInteractions(full, projected);
    }
}
