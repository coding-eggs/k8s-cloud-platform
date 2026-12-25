package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.k8s.K8sStorageClassClient;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.platformapi.k8s.VolumeSnapshotClassClient;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

/** 验证存储控制器和节点就绪程度对选项的影响。 */
class StorageClassOptionsTest {
    private final AuthContext auth = mock(AuthContext.class);
    private final PlatformTenantMapper tenants = mock(PlatformTenantMapper.class);
    private final K8sPipelineClient projected = mock(K8sPipelineClient.class);
    private final K8sClient full = mock(K8sClient.class);
    private final ClusterComponentService components = mock(ClusterComponentService.class);
    private final StorageClassService storage = new StorageClassService(full, projected, mock(K8sStorageClassClient.class),
            auth, tenants, components);

    private StorageClassProvisionerDTO sc(String name, String driver, boolean isDefault) {
        StorageClassProvisionerDTO sc = new StorageClassProvisionerDTO();
        sc.setName(name);
        sc.setProvisioner(driver);
        sc.setIsDefault(isDefault);
        return sc;
    }

    @Test
    void partialControllerAndNodeCoverageWarnWithoutDisablingDefaultProvisioning() {
        StorageClassProvisionerDTO nfs = sc("shared", "nfs.csi.k8s.io", true);
        nfs.setWarning("卷供应控制器部分就绪（1/2）");
        nfs.setSnapshotWarning("快照控制器部分就绪（1/3）");
        StorageClassProvisionerDTO other = sc("other", "external.csi", false);
        when(projected.storageClassProvisioners("c")).thenReturn(List.of(nfs, other));
        when(components.flags("c")).thenReturn(Map.of("volume-snapshot",
                new ComponentFlagDTO(true, null, List.of(), "节点插件部分就绪（3/4）")));
        when(auth.hatTenantId()).thenReturn("t");
        when(tenants.hasNamespaceAccess("t", "c", "ns")).thenReturn(true);
        List<StorageClassService.Option> options = storage.availability("t", "c", "ns");
        assertThat(options.getFirst().warning()).isNull();
        assertThat(options.getLast().warning()).contains("1/2", "3/4").doesNotContain("快照");
        assertThat(options.getLast().unavailableReason()).isNull();
        storage.requireProvisioning("c", Set.of("", "shared"), "安装");
        nfs.setUnavailableReason("未注册");
        assertThat(storage.provisioners("c").getFirst().getWarning()).isNull();
    }

    @Test
    void blocksUnavailableDriverUnderAnyClassNameIncludingDefaultButLeavesOtherCsiUsable() {
        StorageClassProvisionerDTO stale = sc("fast","driver.longhorn.io",true);
        StorageClassProvisionerDTO other = sc("longhorn","ebs.csi.aws.com",false);
        when(projected.storageClassProvisioners("c")).thenReturn(List.of(stale,other));
        when(components.flags("c")).thenReturn(Map.of("longhorn-storage",
                new ComponentFlagDTO(false,"Longhorn 未安装",List.of("Longhorn"))));
        PvcService service = new PvcService(full,storage,mock(VolumeSnapshotClassClient.class));
        PersistentVolumeClaimDTO claim = new PersistentVolumeClaimDTO(); claim.setClusterId("c");
        assertThatThrownBy(() -> service.create(claim)).hasMessageContaining("Longhorn 未安装");
        claim.setStorageClassName("fast");
        assertThatThrownBy(() -> service.create(claim)).hasMessageContaining("Longhorn 未安装");
        verify(full,never()).create(any());
        claim.setStorageClassName("longhorn");
        service.create(claim);
        verify(full).create(claim);
    }

    @Test
    void failedProbeDisablesOnlyManagedDriversAndSkipsStaticVolumes() {
        StorageClassProvisionerDTO nfs = sc("cloud","nfs.csi.k8s.io",false);
        when(projected.storageClassProvisioners("c")).thenReturn(List.of(nfs));
        when(components.flags("c")).thenThrow(new IllegalStateException("offline"));
        assertThatThrownBy(() -> storage.requireAvailable("c","cloud","创建")).hasMessageContaining("重新探测");
        storage.requireAvailable("c",null,"创建");
        assertThatThrownBy(() -> storage.requireAvailable("c","removed","创建")).hasMessageContaining("未找到存储类");
    }

    @Test
    void componentStorageRejectsMissingDefaultOrStaticProvisionerButAllowsExternalProviders() {
        StorageClassProvisionerDTO local = sc("static", "kubernetes.io/no-provisioner", false);
        StorageClassProvisionerDTO dynamic = sc("cloud", "external.csi", false);
        when(projected.storageClassProvisioners("c")).thenReturn(List.of(local, dynamic));
        assertThatThrownBy(() -> storage.requireProvisioning("c", Set.of(""), "安装")).hasMessageContaining("没有默认");
        assertThatThrownBy(() -> storage.requireProvisioning("c", Set.of("static"), "安装")).hasMessageContaining("不支持动态供给");
        dynamic.setIsDefault(true);
        storage.requireProvisioning("c", Set.of("", "cloud"), "安装");
        verifyNoInteractions(components);
    }

    @Test
    void unavailableSnapshotControllerDoesNotBlockProvisioning() {
        StorageClassProvisionerDTO nfs = sc("cloud","nfs.csi.k8s.io",false);
        nfs.setSnapshotUnavailableReason("快照控制器未就绪");
        when(projected.storageClassProvisioners("c")).thenReturn(List.of(nfs));
        when(components.flags("c")).thenReturn(Map.of("volume-snapshot",new ComponentFlagDTO(true,null,List.of())));
        storage.requireAvailable("c","cloud","创建");
        nfs.setUnavailableReason("驱动未注册");
        assertThatThrownBy(() -> storage.requireAvailable("c","cloud","创建")).hasMessageContaining("驱动未注册");
    }

    @Test
    void tenantAndPlatformDelegateCanSelectStorageByNameOnly() {
        StorageClassProvisionerDTO entry = new StorageClassProvisionerDTO();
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
