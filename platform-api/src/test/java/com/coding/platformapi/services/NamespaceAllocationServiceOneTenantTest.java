package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.models.system.ResponseData;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.platformapi.configs.GlobalExceptionHandler;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.AllocationCreateRequest;
import org.assertj.core.api.Assertions;
import com.coding.common.security.AuthContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 一个命名空间只能归属一个租户（spec 2026-10-31 §3.2）。
 *
 * <p>库里那条唯一键（`V2026_10_31_3`）是兜底，但它要手工重放才生效 —— 代码里必须先判，
 * 否则用户看到的是 SQL 的 Duplicate entry，既看不懂也定位不到。文案要**指名道姓**说清归谁了。
 */
class NamespaceAllocationServiceOneTenantTest {

    private final PlatformTenantMapper tenantMapper = mock(PlatformTenantMapper.class);
    private final PlatformTenantNamespaceMapper allocationMapper = mock(PlatformTenantNamespaceMapper.class);
    private final K8sClusterMapper clusterMapper = mock(K8sClusterMapper.class);
    private final PlatformRbacTemplateMapper templateMapper = mock(PlatformRbacTemplateMapper.class);
    private final K8sProvisioningService provisioning = mock(K8sProvisioningService.class);
    private final K8sLifecycleClient adminClient = mock(K8sLifecycleClient.class);
    private final NamespaceService namespaceService = mock(NamespaceService.class);
    private final AuthContext authContext = mock(AuthContext.class);
    private final RegistryPullSecretService pullSecrets = mock(RegistryPullSecretService.class);

    private final NamespaceAllocationService svc = new NamespaceAllocationService(
            tenantMapper, allocationMapper, clusterMapper, templateMapper,
            provisioning, adminClient, namespaceService, authContext, pullSecrets,
            mock(PlatformTransactionManager.class));

    private PlatformTenant tenant(String id, String name) {
        PlatformTenant t = new PlatformTenant();
        t.setId(id);
        t.setName(name);
        t.setStatus((byte) 1);
        return t;
    }

    private K8sCluster cluster() {
        K8sCluster c = new K8sCluster();
        c.setClusterId("c1");
        c.setEnabled(1);
        return c;
    }

    private PlatformRbacTemplate builtIn() {
        PlatformRbacTemplate t = new PlatformRbacTemplate();
        t.setId("tpl");
        t.setName("ns-admin");
        t.setBuiltIn(1);
        return t;
    }

    private AllocationCreateRequest req(String tenantId, String namespace) {
        AllocationCreateRequest r = new AllocationCreateRequest();
        r.setTenantId(tenantId);
        r.setClusterId("c1");
        r.setNamespace(namespace);
        return r;
    }

    @Test
    void externalNamespaceConflictDoesNotCreateAnAllocationOrRoleBinding() {
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant("t1", "dev"));
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.listAll()).thenReturn(List.of(builtIn()));
        when(adminClient.ensureRequestedNamespace("c1","demo","req",null))
                .thenThrow(new IllegalStateException("命名空间已存在"));
        assertThatThrownBy(() -> svc.createForRequest(req("t1","demo"),"req")).hasMessageContaining("已存在");
        verify(allocationMapper,never()).insert(any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    @Test void unconfirmedGpuQuotaCannotGrantTenantAccessToNewNamespace() {
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant("t1","dev"));
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.listAll()).thenReturn(List.of(builtIn()));
        when(adminClient.ensureRequestedNamespace("c1","demo","req","uid")).thenReturn("uid");
        assertThatThrownBy(() -> svc.createWithGpuQuota(req("t1","demo"),"req","uid",
                uid -> { throw new IllegalStateException("等待准入核验"); })).hasMessageContaining("等待准入核验");
        verify(allocationMapper,never()).insert(any());
        Mockito.verifyNoInteractions(provisioning,pullSecrets);
    }

    @Test
    void aNamespaceAlreadyBelongingToAnotherTenantIsRefusedByName() {
        when(tenantMapper.selectByPrimaryKey("t2")).thenReturn(tenant("t2", "ops"));
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.listAll()).thenReturn(List.of(builtIn()));

        PlatformTenantNamespace holder = new PlatformTenantNamespace();
        holder.setTenantId("t1");
        holder.setClusterId("c1");
        holder.setNamespace("ns-a");
        when(allocationMapper.selectByClusterAndNs("c1", "ns-a")).thenReturn(List.of(holder));
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant("t1", "dev"));

        assertThatThrownBy(() -> svc.create(req("t2", "ns-a")))
                .as("文案要说清是哪个租户占着，管理员才知道去取消哪一条")
                .hasMessageContaining("dev");
        verify(allocationMapper, never()).insert(any());
    }

    @Test void existingCaStorageIsBlockedBeforeOwnershipOrRbacChanges() {
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant("t1", "dev"));
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.listAll()).thenReturn(List.of(builtIn()));
        Mockito.doThrow(new IllegalStateException("CA")).when(adminClient).checkCaStorage("c1","demo");
        assertThatThrownBy(() -> svc.create(req("t1","demo"))).hasMessage("CA");
        verify(clusterMapper).lockLifecycle("c1");
        verify(allocationMapper,never()).insert(any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    @Test void protectedNamespaceDoesNotTrustAMutableDisplayName() {
        PlatformTenant tenant = tenant("t1","default");
        tenant.setServiceAccount("business");
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant);
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(namespaceService.protectedNamespace("default")).thenReturn(true);
        AllocationCreateRequest request = req("t1","default");
        Assertions.assertThat(svc.preview(request).conflicts()).isNotEmpty();
        tenant.setServiceAccount("default");
        tenant.setName("renamed");
        Assertions.assertThat(svc.preview(request).conflicts()).isEmpty();
        request.setExpiresAt(System.currentTimeMillis() + 60000);
        Assertions.assertThat(svc.preview(request).conflicts()).isNotEmpty();
    }

    @Test void adoptionRequiresCurrentUidAndExplicitConfirmation() {
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant("t1","dev"));
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.listAll()).thenReturn(List.of(builtIn()));
        when(adminClient.namespaceUid("c1","demo")).thenReturn("current");
        when(adminClient.recoveryPreview("c1","demo")).thenReturn(
                new NamespaceRecoveryPreview("current",1,List.of(),List.of()));
        AllocationCreateRequest request = req("t1","demo");
        assertThatThrownBy(() -> svc.create(request))
                .isInstanceOfSatisfying(CloudPlatformException.class, ex -> {
                    ResponseData<String> response = new GlobalExceptionHandler().handleCloudPlatformException(ex);
                    Assertions.assertThat(response.getCode())
                            .isEqualTo(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION.getCode());
                    Assertions.assertThat(response.getMsg()).contains("重新预览", "确认分配");
                });
        request.setExpectedUid("current");
        assertThatThrownBy(() -> svc.create(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("完整的命名空间名称「demo」");
        request.setExpectedUid("old");
        request.setConfirmation("demo");
        assertThatThrownBy(() -> svc.create(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("重新预览");
        request.setExpectedUid("current");
        when(allocationMapper.adoptionConflicts(any())).thenReturn(List.of("原租户应用"));
        assertThatThrownBy(() -> svc.create(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("原租户应用");
        verify(allocationMapper,never()).insert(any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    @Test void manualRetryGrantsOnlyAfterRecheckingTheOriginalAllocation() {
        PlatformTenant tenant = tenant("t1","dev");
        tenant.setServiceAccount("dev");
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant);
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.selectByPrimaryKey("tpl")).thenReturn(builtIn());
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("alloc");
        row.setTenantId("t1");
        row.setClusterId("c1");
        row.setNamespace("demo");
        row.setRoleTemplateId("tpl");
        row.setNamespaceUid("uid");
        row.setLifecycle("ALLOCATION_FAILED");
        when(allocationMapper.selectByPrimaryKey("alloc")).thenReturn(row);
        when(allocationMapper.selectByClusterAndNs("c1","demo")).thenReturn(List.of(row));
        when(adminClient.namespaceUid("c1","demo")).thenReturn("uid");
        when(allocationMapper.claimRetry(ArgumentMatchers.eq("alloc"),ArgumentMatchers.anyLong()))
                .thenAnswer(call -> {
                    row.setLifecycle("ALLOCATING");
                    row.setLifecycleAttemptAt(call.getArgument(1));
                    return 1;
                });
        when(allocationMapper.lock("alloc")).thenReturn(row);
        when(allocationMapper.finishAllocation(ArgumentMatchers.eq("alloc"),ArgumentMatchers.anyLong(),
                ArgumentMatchers.eq("ACTIVE"),ArgumentMatchers.isNull())).thenReturn(1);
        Assertions.assertThat(svc.retry("alloc").getLifecycle()).isEqualTo("ACTIVE");
        InOrder order = Mockito.inOrder(allocationMapper,provisioning);
        order.verify(allocationMapper).lock("alloc");
        order.verify(provisioning).ensureRoleBinding("c1","t1","demo","dev","ns-admin");
        order.verify(allocationMapper).finishAllocation("alloc",row.getLifecycleAttemptAt(),"ACTIVE",null);
        verify(allocationMapper,never()).insert(any());
    }

    @Test void failedSetupKeepsTheOriginalAllocationForRetry() {
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(tenant("t1","dev"));
        when(tenantMapper.lockEnabled("t1")).thenReturn("t1");
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        when(templateMapper.listAll()).thenReturn(List.of(builtIn()));
        when(adminClient.ensureRequestedNamespace("c1","demo","request",null)).thenReturn("uid");
        when(adminClient.namespaceUid("c1","demo")).thenReturn("replacement");
        assertThatThrownBy(() -> svc.createForRequest(req("t1","demo"),"request")).hasMessageContaining("重建");
        verify(allocationMapper).finishAllocation(ArgumentMatchers.eq("request"), ArgumentMatchers.anyLong(),
                ArgumentMatchers.eq("ALLOCATION_FAILED"),any());
        verify(allocationMapper,never()).deleteByPrimaryKey(any());
        Mockito.verifyNoInteractions(provisioning);
    }
}
