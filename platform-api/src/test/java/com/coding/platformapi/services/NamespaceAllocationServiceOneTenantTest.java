package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PolicyRuleDTO;
import com.coding.common.models.k8s.dto.admin.NamespaceRecoveryPreview;
import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.data.models.system.UserTenantInfo;
import com.coding.platformapi.configs.GlobalExceptionHandler;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.AllocationCreateRequest;
import com.coding.platformapi.models.AllocationQueryRequest;
import org.assertj.core.api.Assertions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.transaction.PlatformTransactionManager;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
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

    /** 填充同一租户和显式角色模板，让重试和审批复用相同的分配身份。 */
    private PlatformTenantNamespace existingAllocation(String state, String uid) {
        PlatformTenant owner = tenant("t1", "dev");
        owner.setServiceAccount("dev");
        when(tenantMapper.selectByPrimaryKey("t1")).thenReturn(owner);
        when(clusterMapper.selectByPrimaryKey("c1")).thenReturn(cluster());
        PlatformRbacTemplate template = builtIn();
        template.setRules("rules");
        when(templateMapper.selectByPrimaryKey("tpl")).thenReturn(template);
        when(templateMapper.listAll()).thenReturn(List.of(template));

        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("alloc");
        row.setTenantId("t1");
        row.setClusterId("c1");
        row.setNamespace("demo");
        row.setRoleTemplateId("tpl");
        row.setLifecycle(state);
        row.setNamespaceUid(uid);
        when(allocationMapper.selectByPrimaryKey("alloc")).thenReturn(row);
        when(allocationMapper.selectByClusterAndNs("c1", "demo")).thenReturn(List.of(row));
        return row;
    }

    /** 重试使用数据库认领的时间戳。加锁查询单独返回一行，不能靠修改第一次查询的对象通过复核。 */
    private PlatformTenantNamespace claimAttempt() {
        PlatformTenantNamespace locked = new PlatformTenantNamespace();
        locked.setLifecycle("ALLOCATING");
        locked.setNamespaceUid("uid");
        when(allocationMapper.claimRetry(eq("alloc"), anyLong())).thenAnswer(call -> {
            locked.setLifecycleAttemptAt(call.getArgument(1));
            return 1;
        });
        when(allocationMapper.lock("alloc")).thenReturn(locked);
        when(adminClient.namespaceUid("c1", "demo")).thenReturn("uid");
        return locked;
    }

    /** 原申请已经生效仍需核对 UID 和执行配额回调，但不能再次认领或授权。 */
    @Test
    void activeApprovalVerifiesNamespaceAndRunsQuotaBeforeReturning() {
        PlatformTenantNamespace active = existingAllocation("ACTIVE", "uid");
        when(adminClient.ensureRequestedNamespace("c1", "demo", "alloc", "uid")).thenReturn("uid");
        List<String> applied = new ArrayList<>();

        assertThat(svc.createWithGpuQuota(req("t1", "demo"), "alloc", "uid", applied::add)).isSameAs(active);
        assertThat(applied).containsExactly("uid");
        verify(adminClient).ensureRequestedNamespace("c1", "demo", "alloc", "uid");
        verify(allocationMapper, never()).insert(any());
        verify(allocationMapper, never()).claimRetry(any(), anyLong());
        verify(allocationMapper, never()).finishAllocation(any(), anyLong(), any(), any());
        verify(adminClient, never()).ensureAllocationLabel(any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    /** 配额回调异常必须在认领前原样传出，保留上次分配的状态和错误。 */
    @Test
    void quotaFailureDoesNotClaimOrOverwriteAnEarlierAttempt() {
        PlatformTenantNamespace previous = existingAllocation("ALLOCATION_FAILED", "uid");
        previous.setLifecycleError("上次分配失败");
        when(adminClient.ensureRequestedNamespace("c1", "demo", "alloc", "uid")).thenReturn("uid");
        IllegalStateException failure = new IllegalStateException("配额写入失败");

        assertThatThrownBy(() -> svc.createWithGpuQuota(req("t1", "demo"), "alloc", "uid", uid -> {
            assertThat(uid).isEqualTo("uid");
            throw failure;
        })).isSameAs(failure);
        assertThat(previous.getLifecycle()).isEqualTo("ALLOCATION_FAILED");
        assertThat(previous.getLifecycleError()).isEqualTo("上次分配失败");
        verify(allocationMapper, never()).claimRetry(any(), anyLong());
        verify(allocationMapper, never()).finishAllocation(any(), anyLong(), any(), any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    /** 手动重试不能套用审批已生效时的提前返回，也不能把未认领的分配写为失败。 */
    @Test
    void manualRetryOfActiveAllocationIsRejectedByClaim() {
        existingAllocation("ACTIVE", "uid");
        assertThatThrownBy(() -> svc.retry("alloc")).hasMessage("分配状态已变化或仍在执行，请稍后再试");
        verify(allocationMapper).claimRetry(eq("alloc"), anyLong());
        verify(allocationMapper, never()).finishAllocation(any(), anyLong(), any(), any());
        Mockito.verifyNoInteractions(adminClient, provisioning, pullSecrets);
    }

    /** 原记录消失、租户变化或分配 ID 已更换时，手动重试不能复用同名空间。 */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "owner", "id"})
    void manualRetryRequiresTheOriginalOwnerAndAllocation(String change) {
        existingAllocation("ALLOCATION_FAILED", "uid");
        PlatformTenantNamespace other = new PlatformTenantNamespace();
        other.setId("id".equals(change) ? "replacement" : "alloc");
        other.setTenantId("owner".equals(change) ? "another" : "t1");
        when(allocationMapper.selectByClusterAndNs("c1", "demo"))
                .thenReturn("missing".equals(change) ? List.of() : List.of(other));

        assertThatThrownBy(() -> svc.retry("alloc")).hasMessage("原分配已失效，请刷新");
        verify(allocationMapper, never()).claimRetry(any(), anyLong());
        verify(allocationMapper, never()).insert(any());
        Mockito.verifyNoInteractions(adminClient, provisioning, pullSecrets);
    }

    /** 手动重试仍要检查系统空间的代管限制，不能因为跳过首次预览而放行。 */
    @Test
    void retryRechecksTheProtectedNamespaceBeforeClaim() {
        existingAllocation("ALLOCATION_FAILED", "uid");
        when(namespaceService.protectedNamespace("demo")).thenReturn(true);
        assertThatThrownBy(() -> svc.retry("alloc")).hasMessageContaining("系统空间仅允许由平台默认租户");
        verify(allocationMapper, never()).claimRetry(any(), anyLong());
        Mockito.verifyNoInteractions(adminClient, provisioning, pullSecrets);
    }

    /** 审批续跑未指定 GPU 空间 UID 时沿用台账 UID。认领失败后不能覆盖仍在执行的任务。 */
    @ParameterizedTest
    @ValueSource(strings = {"ALLOCATING", "ALLOCATION_FAILED"})
    void resumedApprovalChecksStoredUidBeforeClaim(String state) {
        existingAllocation(state, "uid");
        when(adminClient.ensureRequestedNamespace("c1", "demo", "alloc", "uid")).thenReturn("uid");
        assertThatThrownBy(() -> svc.createForRequest(req("t1", "demo"), "alloc"))
                .hasMessage("分配状态已变化或仍在执行，请稍后再试");
        InOrder order = Mockito.inOrder(namespaceService, adminClient, allocationMapper);
        order.verify(namespaceService).assertTenantNamespaceName("demo");
        order.verify(adminClient).ensureRequestedNamespace("c1", "demo", "alloc", "uid");
        order.verify(allocationMapper).claimRetry(eq("alloc"), anyLong());
        verify(allocationMapper, never()).insert(any());
        verify(allocationMapper, never()).finishAllocation(any(), anyLong(), any(), any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    /** 回收中的分配和 UID 已改变的空间都必须在审批准备阶段拒绝。 */
    @ParameterizedTest
    @CsvSource({"DELETING,uid,分配已进入回收流程", "ALLOCATION_FAILED,replaced,分配的空间已被重建"})
    void approvalRejectsInvalidTargetBeforeClaim(String state, String uid, String message) {
        existingAllocation(state, uid);
        List<String> applied = new ArrayList<>();
        assertThatThrownBy(() -> svc.createWithGpuQuota(req("t1", "demo"), "alloc", "uid", applied::add))
                .hasMessage(message);
        assertThat(applied).isEmpty();
        verify(allocationMapper, never()).claimRetry(any(), anyLong());
        verify(allocationMapper, never()).finishAllocation(any(), anyLong(), any(), any());
        Mockito.verifyNoInteractions(adminClient, provisioning, pullSecrets);
    }

    /** 空 UID 不写入数据库。有效 UID 绑定未命中时也不能进入资源准备。 */
    @ParameterizedTest
    @NullAndEmptySource
    @ValueSource(strings = {" ", "uid"})
    void missingOrUnboundUidFailsOnlyThisAttempt(String uid) {
        existingAllocation("ALLOCATION_FAILED", null);
        PlatformTenantNamespace locked = claimAttempt();
        when(adminClient.ensureRequestedNamespace("c1", "demo", "alloc", null)).thenReturn(uid);

        assertThatThrownBy(() -> svc.retry("alloc")).hasMessage("无法记录分配的空间 UID");
        if ("uid".equals(uid)) {
            verify(allocationMapper).bindUid("alloc", uid, locked.getLifecycleAttemptAt());
        } else {
            verify(allocationMapper, never()).bindUid(any(), any(), anyLong());
        }
        verify(allocationMapper).finishAllocation("alloc", locked.getLifecycleAttemptAt(),
                "ALLOCATION_FAILED", "无法记录分配的空间 UID");
        verify(namespaceService, never()).ensureDefaultLimitRange(any(), any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }

    /** 行被删除、状态已变化或台账 UID 被替换时，均在授权前停止。时间戳接替另由数据库并发测试验证。 */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "state", "uid"})
    void changedAllocationStopsBeforeLabelAndRoleBinding(String change) {
        existingAllocation("ALLOCATION_FAILED", "uid");
        PlatformTenantNamespace locked = claimAttempt();
        switch (change) {
            case "missing" -> when(allocationMapper.lock("alloc")).thenReturn(null);
            case "state" -> locked.setLifecycle("DELETING");
            case "uid" -> locked.setNamespaceUid("replaced");
            default -> throw new AssertionError(change);
        }

        assertThatThrownBy(() -> svc.retry("alloc")).hasMessage("本次分配已被其他任务接替，请刷新");
        verify(allocationMapper).finishAllocation("alloc", locked.getLifecycleAttemptAt(),
                "ALLOCATION_FAILED", "本次分配已被其他任务接替，请刷新");
        verify(adminClient, never()).ensureAllocationLabel(any());
        verify(provisioning, never()).ensureRoleBinding(any(), any(), any(), any(), any());
        Mockito.verifyNoInteractions(pullSecrets);
    }

    /** 复核通过后才补标签、绑定角色和下发拉取凭据。即使集群侧成功，状态更新也必须命中一行。 */
    @ParameterizedTest
    @ValueSource(ints = {0, 1})
    void activationRequiresTheCurrentAttemptAndPreservesGrantOrder(int changed) {
        PlatformTenantNamespace original = existingAllocation("ALLOCATION_FAILED", "uid");
        original.setLifecycleError("previous error");
        PlatformTenantNamespace locked = claimAttempt();
        List<PolicyRuleDTO> rules = List.of(mock(PolicyRuleDTO.class));
        when(provisioning.parseRules("rules")).thenReturn(rules);
        when(allocationMapper.finishAllocation(eq("alloc"), anyLong(), eq("ACTIVE"), isNull())).thenReturn(changed);

        if (changed == 1) {
            assertThat(svc.retry("alloc")).isSameAs(original);
            assertThat(original.getLifecycle()).isEqualTo("ACTIVE");
            assertThat(original.getLifecycleError()).isNull();
        } else {
            assertThatThrownBy(() -> svc.retry("alloc")).hasMessage("本次分配已被其他任务接替，请刷新");
            assertThat(original.getLifecycle()).isEqualTo("ALLOCATION_FAILED");
        }

        long attemptAt = locked.getLifecycleAttemptAt();
        InOrder order = Mockito.inOrder(allocationMapper, adminClient, namespaceService, provisioning, pullSecrets);
        order.verify(allocationMapper).claimRetry("alloc", attemptAt);
        order.verify(adminClient).namespaceUid("c1", "demo");
        order.verify(namespaceService).ensureDefaultLimitRange("c1", "demo");
        order.verify(provisioning).parseRules("rules");
        order.verify(provisioning).syncClusterRole("c1", "tn-tpl-ns-admin", rules);
        order.verify(adminClient).ensureTenantSa("c1", "dev");
        order.verify(allocationMapper).lock("alloc");
        order.verify(adminClient).namespaceUid("c1", "demo");
        order.verify(adminClient).ensureAllocationLabel("alloc");
        order.verify(provisioning).ensureRoleBinding("c1", "t1", "demo", "dev", "ns-admin");
        order.verify(pullSecrets).ensureQuietly("c1", "t1", "demo");
        order.verify(allocationMapper).finishAllocation("alloc", attemptAt, "ACTIVE", null);
        if (changed == 0) {
            order.verify(allocationMapper).finishAllocation("alloc", attemptAt, "ALLOCATION_FAILED",
                    "本次分配已被其他任务接替，请刷新");
        }
        order.verifyNoMoreInteractions();
    }

    /** 同步角色失败时不能创建 SA 或进入授权事务，异常没有消息时沿用原失败文案。 */
    /** 历史行可通过多种筛选方式返回，展示层不能改写 Mapper 持有的原始对象。 */
    @ParameterizedTest
    @ValueSource(strings = {"token", "tenant", "cluster", "all"})
    void allocationViewsExposeOnlyKnownFailureReasons(String scope) {
        PlatformTenantNamespace row = new PlatformTenantNamespace();
        row.setId("a");
        row.setLifecycle("ALLOCATION_FAILED");
        row.setLifecycleError("https://internal/secret-marker");
        AllocationQueryRequest query = new AllocationQueryRequest();
        switch (scope) {
            case "token" -> {
                UserTenantInfo tenant = new UserTenantInfo();
                tenant.setTenantId("mine");
                when(authContext.current()).thenReturn(TokenUserInfo.builder().tenantInfo(tenant).build());
                query.setTenantId("other");
                when(allocationMapper.listByTenantWithClusterName("mine")).thenReturn(List.of(row));
            }
            case "tenant" -> {
                query.setTenantId("t");
                when(allocationMapper.listByTenantWithClusterName("t")).thenReturn(List.of(row));
            }
            case "cluster" -> {
                query.setClusterId("c");
                when(allocationMapper.listByCluster("c")).thenReturn(List.of(row));
            }
            default -> when(allocationMapper.listAll()).thenReturn(List.of(row));
        }
        PlatformTenantNamespace view = svc.list(query).getFirst();
        assertThat(view.getId()).isEqualTo("a");
        assertThat(view.getLifecycleError()).contains("分配").doesNotContain("secret-marker");
        assertThat(row.getLifecycleError()).isEqualTo("https://internal/secret-marker");
        verify(allocationMapper, never()).listByTenantWithClusterName("other");
    }

    @Test
    void resourceFailureKeepsTheCauseAndStopsBeforeGrant() {
        existingAllocation("ALLOCATION_FAILED", "uid");
        PlatformTenantNamespace locked = claimAttempt();
        IllegalStateException failure = new IllegalStateException();
        Mockito.doThrow(failure).when(provisioning).syncClusterRole(any(), any(), any());

        assertThatThrownBy(() -> svc.retry("alloc")).isSameAs(failure);
        verify(allocationMapper).finishAllocation("alloc", locked.getLifecycleAttemptAt(),
                "ALLOCATION_FAILED", "分配失败");
        verify(adminClient, never()).ensureTenantSa(any(), any());
        verify(allocationMapper, never()).lock(any());
        Mockito.verifyNoInteractions(pullSecrets);
    }

    /** 审批确认空间后首次插入冲突，不能把同名目标的分配改成失败。 */
    @Test
    void insertFailureDoesNotAttemptFailureWriteback() {
        existingAllocation("ACTIVE", "uid");
        when(allocationMapper.selectByClusterAndNs("c1", "demo")).thenReturn(List.of());
        when(tenantMapper.lockEnabled("t1")).thenReturn("t1");
        when(adminClient.ensureRequestedNamespace("c1", "demo", "alloc", null)).thenReturn("uid");
        DuplicateKeyException failure = new DuplicateKeyException("duplicate");
        when(allocationMapper.insert(any())).thenThrow(failure);

        assertThatThrownBy(() -> svc.createForRequest(req("t1", "demo"), "alloc")).isSameAs(failure);
        InOrder order = Mockito.inOrder(adminClient, clusterMapper, tenantMapper, allocationMapper);
        order.verify(adminClient).ensureRequestedNamespace("c1", "demo", "alloc", null);
        order.verify(clusterMapper).lockLifecycle("c1");
        order.verify(adminClient).checkCaStorage("c1", "demo");
        order.verify(tenantMapper).lockEnabled("t1");
        order.verify(allocationMapper).insert(any());
        verify(allocationMapper, never()).finishAllocation(any(), anyLong(), any(), any());
        Mockito.verifyNoInteractions(provisioning, pullSecrets);
    }
}
