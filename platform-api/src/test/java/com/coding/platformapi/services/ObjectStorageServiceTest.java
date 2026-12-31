package com.coding.platformapi.services;

import com.coding.common.audit.AuditAspect;
import com.coding.common.audit.AuditRecorder;
import com.coding.common.audit.AuditTargetResolver;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.lock.DistributedLockExecutor;
import com.coding.common.models.objectstorage.ObjectBucketDTO;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.common.models.objectstorage.ObjectListResultDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.system.PlatformObjectBucketMapper;
import com.coding.data.mapper.system.PlatformObjectCredentialMapper;
import com.coding.data.mapper.system.PlatformObjectQuotaMapper;
import com.coding.data.models.system.PlatformObjectBucket;
import com.coding.data.models.system.PlatformAuditLog;
import com.coding.data.models.system.PlatformObjectCredential;
import com.coding.data.models.system.PlatformObjectQuota;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.configs.ObjectStorageProperties;
import com.coding.platformapi.controllers.ObjectStorageController;
import com.coding.platformapi.k8s.K8sObjectStorageClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.ObjectStorageBucketAnonymous;
import com.coding.platformapi.models.ObjectStorageBucketQuota;
import com.coding.platformapi.models.ObjectStorageBucketRef;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.ObjectStorageCreateBucket;
import com.coding.platformapi.models.ObjectStorageObjectQuery;
import com.coding.platformapi.models.ObjectStorageObjectRef;
import com.coding.platformapi.models.ObjectStorageObjectUpload;
import com.coding.platformapi.models.ObjectStorageQuery;
import com.coding.platformapi.models.ObjectStorageQuotaView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.springframework.http.HttpMethod;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.io.InputStream;
import java.time.Duration;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证存储桶命名与租户隔离。 */
class ObjectStorageServiceTest {

    private PlatformObjectBucketMapper buckets;
    private PlatformObjectCredentialMapper credentials;
    private PlatformObjectQuotaMapper quotas;
    private K8sObjectStorageClient s3;
    private ClusterComponentService components;
    private ClusterService clusters;
    private ObjectStorageProperties properties;
    private DistributedLockExecutor locks;
    private ObjectStorageService service;

    @BeforeEach
    void setUp() {
        buckets = mock(PlatformObjectBucketMapper.class);
        when(buckets.insert(any())).thenReturn(1);
        credentials = mock(PlatformObjectCredentialMapper.class);
        quotas = mock(PlatformObjectQuotaMapper.class);
        s3 = mock(K8sObjectStorageClient.class);
        when(s3.listBuckets(anyString(), anyString())).thenReturn(List.of(
                new ObjectBucketDTO(ObjectStorageService.bucketName("t_acme", "logs"), "2026-01-01T00:00Z")));
        components = mock(ClusterComponentService.class);
        clusters = mock(ClusterService.class);
        // 默认：集群没单独配地址 → 按组件安装位置推导（集群内 DNS）
        when(clusters.objectStorageUrl("c1")).thenReturn(null);
        properties = new ObjectStorageProperties();
        locks = mock(DistributedLockExecutor.class);
        when(locks.acquire(anyString(), any(Duration.class))).thenReturn(() -> { });
        service = new ObjectStorageService(buckets, credentials, quotas, s3, components, clusters, properties, locks);
    }

    /** 远端已签发但无法交付时，只撤销刚创建的身份，不删除原桶或其他凭据。 */
    @ParameterizedTest
    @ValueSource(strings = {"read", "missing", "wrong", "insert", "zero", "commit"})
    void failedDeliveryRevokesOnlyTheNewIdentity(String failure) {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));
        when(s3.createCredential(eq("c1"), anyString(), anyString(), anyString(), any()))
                .thenReturn("issued-key");
        when(s3.getCredential(eq("c1"), anyString())).thenAnswer(call -> switch (failure) {
            case "read" -> throw new IllegalStateException("read");
            case "missing" -> null;
            case "wrong" -> new ObjectCredentialDTO("wrong", "unused");
            default -> new ObjectCredentialDTO("issued-key", "fixture");
        });
        when(credentials.insert(any())).thenAnswer(call -> {
            PlatformObjectCredential record = call.getArgument(0);
            if ("commit".equals(failure)) {
                Mockito.doReturn(record).when(credentials).selectById(record.getId());
                throw new IllegalStateException("commit");
            }
            if ("insert".equals(failure)) {
                throw new IllegalStateException("insert");
            }
            return "zero".equals(failure) ? 0 : 1;
        });

        assertThatThrownBy(() -> service.issueCredential(new ObjectStorageBucketRef(null, null, "obk1"), "admin"))
                .isInstanceOf(RuntimeException.class).hasMessageNotContaining("issued-key").hasMessageNotContaining("fixture");

        ArgumentCaptor<String> identity = ArgumentCaptor.captor();
        ArgumentCaptor<String> secret = ArgumentCaptor.captor();
        verify(s3).createCredential(eq("c1"), anyString(), identity.capture(), secret.capture(), any());
        verify(s3).revokeCredential(eq("c1"), anyString(), eq(identity.getValue()), eq(secret.getValue()));
        verify(s3, never()).deleteBucket(anyString(), anyString(), anyString());
        if ("commit".equals(failure)) {
            ArgumentCaptor<PlatformObjectCredential> inserted = ArgumentCaptor.captor();
            verify(credentials).insert(inserted.capture());
            verify(credentials).revoke(eq(inserted.getValue().getId()), any());
        } else {
            verify(credentials, never()).revoke(anyString(), any());
        }
    }

    /** 完整凭据交付后只能由使用方决定轮换时机。 */
    @Test
    void issuedCredentialMatchesTheStoredIdentity() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));
        when(s3.createCredential(eq("c1"), anyString(), anyString(), anyString(), any())).thenReturn("issued-key");
        when(s3.getCredential(eq("c1"), anyString())).thenReturn(new ObjectCredentialDTO("issued-key", "fixture"));
        when(credentials.insert(any())).thenReturn(1);

        ObjectCredentialDTO issued = service.issueCredential(new ObjectStorageBucketRef(null, null, "obk1"), "admin");

        assertThat(issued.getSecretKey()).isEqualTo("fixture");
        verify(credentials).insert(Mockito.argThat(record -> issued.getAccessKey().equals(record.getAccessKey())));
        verify(s3, never()).revokeCredential(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void bucketNameCarriesTheTenantPrefixSoTenantsCannotCollide() {
        String a = ObjectStorageService.bucketName("t_acme", "logs");
        String b = ObjectStorageService.bucketName("t_beta", "logs");
        assertThat(a).startsWith("t-").endsWith("-logs");
        assertThat(a).isNotEqualTo(b);
        assertThat(a.length()).isLessThanOrEqualTo(63);
    }

    @Test
    void createBucketRejectsWhenTheTenantHitsItsQuota() {
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(2);
        when(quotas.selectByClusterTenant("c1", "t_acme")).thenReturn(quota("t_acme", 2));

        assertThatThrownBy(() -> service.createBucket(
                new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, null), "admin"))
                .hasMessageContaining("上限");
        verify(s3, never()).createBucket(anyString(), anyString(), anyString());
        verify(buckets, never()).insert(any());
    }

    @Test
    void createBucketUsesTheDefaultQuotaWhenNoRowExists() {
        // 没有配额行 = 默认 10；用量 10 时拒绝
        when(buckets.countActiveByTenant("c1", "t_acme"))
                .thenReturn(properties.getDefaultMaxBuckets());

        assertThatThrownBy(() -> service.createBucket(
                new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, null), "admin"))
                .hasMessageContaining("上限");
    }

    @Test
    void createBucketCreatesRemotelyThenWritesTheLedger() {
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(0);
        service.createBucket(new ObjectStorageCreateBucket("c1", "t_acme", "logs", "日志", null), "admin");

        verify(s3).createBucket("c1", "http://seaweedfs-s3.platform-storage:8333",
                ObjectStorageService.bucketName("t_acme", "logs"));
        ArgumentCaptor<PlatformObjectBucket> captor = ArgumentCaptor.forClass(PlatformObjectBucket.class);
        verify(buckets).insert(captor.capture());
        assertThat(captor.getValue().getTenantId()).isEqualTo("t_acme");
        assertThat(captor.getValue().getStatus()).isEqualTo("ACTIVE");
        assertThat(captor.getValue().getBucket()).endsWith("-logs");
    }

    @Test
    void platformDialsTheClustersOwnObjectStorageAddress() {
        // 集群管理里填了地址 → 用它（平台在集群外、或业务集群时的暴露地址）
        when(clusters.objectStorageUrl("c1")).thenReturn("http://192.168.31.80:38333");
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(0);

        service.createBucket(new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, null), "admin");

        verify(s3).createBucket("c1", "http://192.168.31.80:38333",
                ObjectStorageService.bucketName("t_acme", "logs"));
    }

    @Test
    void platformFallsBackToTheDerivedInClusterAddress() {
        // 没配 → 按组件安装位置推导（release 的 fullnameOverride + 命名空间）
        when(clusters.objectStorageUrl("c1")).thenReturn("  ");
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(0);

        service.createBucket(new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, null), "admin");

        verify(s3).createBucket("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                ObjectStorageService.bucketName("t_acme", "logs"));
    }

    @Test
    void createBucketNeedsAClusterNotInstalledErrorIsActionable() {
        when(components.seaweedUnavailableReason("c1")).thenReturn("当前集群未安装 SeaweedFS，请先安装该组件");
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(0);

        assertThatThrownBy(() -> service.createBucket(
                new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, null), "admin"))
                .hasMessageContaining("未安装 SeaweedFS");
        Mockito.verifyNoInteractions(s3);
    }

    @Test
    void tenantsOnlySeeTheirOwnBuckets() {
        PlatformObjectBucket mine = row("obk1", "t_acme", "t-aaaa-logs");
        when(buckets.selectByTenant("c1", "t_acme")).thenReturn(List.of(mine));

        List<ObjectStorageBucketView> views = service.listBuckets("c1", "t_acme");
        assertThat(views).hasSize(1);
        assertThat(views.get(0).getBucket()).isEqualTo("t-aaaa-logs");
        verify(buckets, never()).selectByCluster(anyString());
    }

    @Test
    void adminWithoutTenantSeesEverything() {
        when(buckets.selectByCluster("c1")).thenReturn(List.of(
                row("obk1", "t_acme", "t-aaaa-logs"), row("obk2", "t_beta", "t-bbbb-logs")));
        assertThat(service.listBuckets("c1", null)).hasSize(2);
        verify(buckets, never()).selectByTenant(anyString(), anyString());
    }

    @Test
    void aTenantCannotReadObjectsOfSomeoneElsesBucket() {
        PlatformObjectBucket other = row("obk1", "t_beta", "t-bbbb-logs");
        when(buckets.selectById("obk1")).thenReturn(other);

        assertThatThrownBy(() -> service.listObjects(
                new ObjectStorageObjectQuery(
                        "c1", "t_acme", "obk1", null, null, 50, null),
                "t_acme"))
                .hasMessageContaining("无权");
        verify(s3, never()).listObjects(anyString(), anyString(), anyString(), any(), any(), any(), any());
    }

    @Test
    void missingSeaweedBlocksPublishingButStillAllowsRevocation() {
        PlatformObjectBucket row = row("obk1", "t_acme", "t-aaaa-logs");
        when(buckets.selectById("obk1")).thenReturn(row);
        when(components.seaweedUnavailableReason("c1")).thenReturn("SeaweedFS 未安装");
        assertThatThrownBy(() -> service.setAnonymousRead(
                new ObjectStorageBucketAnonymous("obk1", null, true), null, "admin"))
                .hasMessageContaining("SeaweedFS 未安装");
        verify(s3, never()).setAnonymousRead("c1", "t-aaaa-logs", true);
        row.setAnonymousRead(true);
        service.setAnonymousRead(new ObjectStorageBucketAnonymous(
                "obk1", null, false), null, "admin");
        verify(s3).setAnonymousRead("c1", "t-aaaa-logs", false);
    }

    @Test
    void adminCanPublishABucketForAnonymousRead() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));

        service.setAnonymousRead(new ObjectStorageBucketAnonymous(
                "obk1", null, true), null, "admin");

        verify(s3).setAnonymousRead("c1", "t-aaaa-logs", true);
        verify(buckets).updateAnonymousRead(eq("obk1"), eq(true), any());
    }

    @Test
    void deletingABucketAlsoDropsItsAnonymousRead() {
        PlatformObjectBucket row = row("obk1", "t_acme", "t-aaaa-logs");
        row.setAnonymousRead(true);
        when(buckets.selectById("obk1")).thenReturn(row);
        when(credentials.selectActiveByBucket("obk1")).thenReturn(List.of());

        service.deleteBucket(new ObjectStorageBucketRef(
                null, null, "obk1"), "admin");

        // 桶删了还留着匿名读的话，同名桶重建后会莫名其妙是公开的
        verify(s3).setAnonymousRead("c1", "t-aaaa-logs", false);
    }

    @Test
    void adminCanChangeAnExistingBucketsQuota() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));

        service.setBucketQuota(new ObjectStorageBucketQuota(
                "obk1", null, 2147483648L), null, "admin");

        verify(s3).setBucketQuota("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                "t-aaaa-logs", 2147483648L);
        verify(buckets).updateQuota(eq("obk1"), eq(2147483648L), any());
    }

    @Test
    void clearingTheQuotaSendsZeroToSeaweedfsAndNullToTheLedger() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));

        service.setBucketQuota(new ObjectStorageBucketQuota(
                "obk1", null, null), null, "admin");

        verify(s3).setBucketQuota("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                "t-aaaa-logs", 0L);
        verify(buckets).updateQuota(eq("obk1"), isNull(), any());
    }

    @Test
    void createBucketPushesTheQuotaToSeaweedfsAndStoresItInTheLedger() {
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(0);

        service.createBucket(new ObjectStorageCreateBucket(
                "c1", "t_acme", "logs", null, 1073741824L), "admin");

        String remote = ObjectStorageService.bucketName("t_acme", "logs");
        String ep = ComponentRecipeCatalog.seaweedS3InClusterEndpoint();
        verify(s3).setBucketQuota("c1", ep, remote, 1073741824L);
        ArgumentCaptor<PlatformObjectBucket> captor = ArgumentCaptor.forClass(PlatformObjectBucket.class);
        verify(buckets).insert(captor.capture());
        assertThat(captor.getValue().getQuotaBytes()).isEqualTo(1073741824L);
    }

    /** 执行面确认本次创建的桶才允许补偿。 */
    @Test
    void createBucketRollsBackWhenTheQuotaCannotBeApplied() {
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(0);
        doThrow(new RuntimeException("boom")).when(s3)
                .setBucketQuota(anyString(), anyString(), anyString(), anyLong());

        assertThatThrownBy(() -> service.createBucket(
                new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, 1024L), "admin"))
                .hasMessageContaining("已回滚");
        verify(s3).deleteBucket("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                ObjectStorageService.bucketName("t_acme", "logs"));
        verify(buckets, never()).insert(any());
    }

    /** 复用已有桶或旧执行面未返回创建标志时，配额失败不能删除同名桶。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void quotaFailureWithoutOwnershipNeverDeletesBucket(boolean missingReceipt) {
        K8sServerGateway gateway = mock(K8sServerGateway.class);
        Mockito.doReturn(missingReceipt ? null : Boolean.FALSE).when(gateway).exchange(
                eq(HttpMethod.POST), eq("/object-storage/buckets/create"), isNull(), any(), any());
        doThrow(new IllegalStateException("private-quota")).when(gateway).exchange(
                eq(HttpMethod.POST), eq("/object-storage/buckets/quota"), isNull(), any(), any());
        ObjectStorageService storage = new ObjectStorageService(buckets, credentials, quotas,
                new K8sObjectStorageClient(gateway), components, clusters, properties, locks);

        CloudPlatformException failure = assertThrows(CloudPlatformException.class,
                () -> storage.createBucket(quotaRequest(), "admin"));
        verify(gateway, never()).exchange(any(), eq("/object-storage/buckets/delete"), any(), any(), any());
        assertThat(failure.getCode()).isEqualTo(5000);
        assertThat(failure.getMsg()).contains("容量", "核对").doesNotContain("已回滚", "private-quota");
        verify(buckets, never()).insert(any());
    }

    /** 删除的回执不明确时不能宣称回滚成功，失败原文不出现在提示和日志。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void failedCompensationReportsUncertainty(CapturedOutput output) {
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
        doThrow(new IllegalStateException("private-quota")).when(s3)
                .setBucketQuota(anyString(), anyString(), anyString(), anyLong());
        doThrow(new IllegalStateException("private-cleanup")).when(s3)
                .deleteBucket(anyString(), anyString(), anyString());

        assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin"))
                .isInstanceOfSatisfying(CloudPlatformException.class, failure -> {
                    assertThat(failure.getCode()).isEqualTo(5000);
                    assertThat(failure.getMsg()).contains("容量", "核对").doesNotContain("已回滚", "private-");
                });
        assertThat(output.getAll()).doesNotContain("private-quota", "private-cleanup");
        verify(s3).deleteBucket("c1", ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                ObjectStorageService.bucketName("t_acme", "logs"));
        verify(buckets, never()).insert(any());
    }

    /** 建桶调用没有收到成功回执时，保留执行面业务码，不进入配额或补偿流程。 */
    @Test
    void lostCreationReceiptDoesNotGrantDeletionRights() {
        CloudPlatformException lost = new CloudPlatformException(10017, "无法确认远端状态");
        doThrow(lost).when(s3).createBucket(anyString(), anyString(), anyString());
        assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin")).isSameAs(lost);
        verify(s3, never()).deleteBucket(any(), any(), any());
        verify(s3, never()).setBucketQuota(any(), any(), any(), any());
        verify(buckets, never()).insert(any());
    }

    /** 台账失败时，核对写入是否已提交。未知结果、其他请求接管或复用旧桶时禁止删桶。 */
    @ParameterizedTest
    @ValueSource(strings = {"zero", "failed", "lost", "other", "unknown", "reused"})
    void bucketInsertFailureReconcilesBeforeCompensation(String phase) {
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(!"reused".equals(phase));
        when(buckets.insert(any())).thenAnswer(call -> {
            PlatformObjectBucket inserted = call.getArgument(0);
            if ("zero".equals(phase)) {
                return 0;
            }
            switch (phase) {
                case "lost" -> Mockito.doReturn(inserted).when(buckets).selectActiveByBucket(anyString(), anyString());
                case "other" -> Mockito.doReturn(row("other", "t_acme", inserted.getBucket()))
                        .when(buckets).selectActiveByBucket(anyString(), anyString());
                case "unknown" -> doThrow(new IllegalStateException("private-read")).when(buckets)
                        .selectActiveByBucket(anyString(), anyString());
                default -> { }
            }
            throw new IllegalStateException("private-insert");
        });

        ObjectStorageCreateBucket request = new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, null);
        if ("lost".equals(phase)) {
            ObjectStorageBucketView result = service.createBucket(request, "admin");
            assertThat(result.getBucket()).isEqualTo(ObjectStorageService.bucketName("t_acme", "logs"));
        } else {
            assertThatThrownBy(() -> service.createBucket(request, "admin"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("登记").hasMessageNotContaining("private-");
        }
        boolean rollback = "failed".equals(phase) || "zero".equals(phase);
        verify(s3, Mockito.times(rollback ? 1 : 0)).deleteBucket(eq("c1"), anyString(),
                eq(ObjectStorageService.bucketName("t_acme", "logs")));
        verify(buckets).insert(any());
    }

    /** 旧桶删除后又出现同名桶或者无法核对远端时，不能仅凭原建桶回执删除。 */
    @ParameterizedTest
    @ValueSource(strings = {"changed", "missing", "undated", "unreadable"})
    void compensationStopsWhenCreationCannotBeConfirmed(String phase) {
        String bucket = ObjectStorageService.bucketName("t_acme", "logs");
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
        Mockito.doAnswer(call -> {
            switch (phase) {
                case "unreadable" -> doThrow(new IllegalStateException("private-list")).when(s3)
                        .listBuckets(anyString(), anyString());
                case "missing" -> Mockito.doReturn(List.of()).when(s3).listBuckets(anyString(), anyString());
                default -> Mockito.doReturn(List.of(new ObjectBucketDTO(bucket,
                        "changed".equals(phase) ? "2026-01-02T00:00Z" : null))).when(s3).listBuckets(anyString(), anyString());
            }
            throw new IllegalStateException("private-quota");
        }).when(s3).setBucketQuota(anyString(), anyString(), anyString(), anyLong());

        assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin"))
                .hasMessageContaining("核对").hasMessageNotContaining("已回滚").hasMessageNotContaining("private-");
        verify(s3, never()).deleteBucket(any(), any(), any());
        verify(buckets, never()).insert(any());
    }

    /** 锁失效后，旧请求不能再触发远程写入、登记或补偿删除。 */
    @ParameterizedTest
    @ValueSource(strings = {"before", "after", "cleanup"})
    void ownershipIsRequiredForEveryWrite(String phase) {
        if ("before".equals(phase)) {
            doThrow(new IllegalStateException("private-lost")).when(locks).requireOwnership(anyString());
        } else if ("after".equals(phase)) {
            when(s3.createBucket(anyString(), anyString(), anyString())).thenAnswer(call -> {
                doThrow(new IllegalStateException("private-lost")).when(locks).requireOwnership(anyString());
                return true;
            });
        } else {
            when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
            Mockito.doAnswer(call -> {
                doThrow(new IllegalStateException("private-lost")).when(locks).requireOwnership(anyString());
                throw new IllegalStateException("private-quota");
            }).when(s3).setBucketQuota(anyString(), anyString(), anyString(), anyLong());
        }
        assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin"))
                .isInstanceOf(CloudPlatformException.class).hasMessageNotContaining("private-").hasMessageNotContaining("已回滚");
        verify(s3, Mockito.times("before".equals(phase) ? 0 : 1)).createBucket(any(), any(), any());
        verify(s3, Mockito.times("cleanup".equals(phase) ? 1 : 0)).setBucketQuota(any(), any(), any(), anyLong());
        verify(s3, never()).deleteBucket(any(), any(), any());
        verify(buckets, never()).insert(any());
    }

    /** 无法获取初始创建时间只禁用补偿，成功的配额设置和平台登记仍应继续。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void unreadableInitialCreationTimeOnlyDisablesRemoval(boolean quotaFailed, CapturedOutput output) {
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
        doThrow(new IllegalStateException("private-bucket-list")).when(s3).listBuckets(anyString(), anyString());
        if (quotaFailed) {
            doThrow(new IllegalStateException("private-quota")).when(s3).setBucketQuota(any(), any(), any(), anyLong());
            assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin"))
                    .hasMessageContaining("核对").hasMessageNotContaining("已回滚");
            verify(buckets, never()).insert(any());
        } else {
            ObjectStorageBucketView result = service.createBucket(quotaRequest(), "admin");
            assertThat(result.getQuotaBytes()).isEqualTo(1024L);
            verify(buckets).insert(any());
        }
        verify(s3).setBucketQuota(any(), any(), any(), eq(1024L));
        verify(s3, never()).deleteBucket(any(), any(), any());
        assertThat(output.getAll()).doesNotContain("private-bucket-list", "private-quota");
    }

    private ObjectStorageCreateBucket quotaRequest() {
        return new ObjectStorageCreateBucket("c1", "t_acme", "logs", null, 1024L);
    }

    @Test
    void uploadRejectsOversizeBeforeReadingTheStream() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));

        assertThatThrownBy(() -> service.uploadObject(
                new ObjectStorageObjectUpload(
                        "obk1", "big.bin", 200L * 1024 * 1024, null),
                "t_acme", 0L, InputStream.nullInputStream()))
                .hasMessageContaining("100MB");
        verify(s3, never()).uploadObject(anyString(), anyString(), anyString(), anyString(),
                any(), anyLong(), any());
    }

    @Test
    void uploadRejectsWhenTheHttpBodyItselfExceedsTheLimit() {
        // 声明 10 字节、实际 Content-Length 很大：两者任一超限都拒
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));

        assertThatThrownBy(() -> service.uploadObject(
                new ObjectStorageObjectUpload("obk1", "x.bin", 10L, null),
                "t_acme", 200L * 1024 * 1024, InputStream.nullInputStream()))
                .hasMessageContaining("100MB");
    }

    @Test
    void uploadNormalisesTheKeyAndPassesTheDeclaredSize() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));
        InputStream in = InputStream.nullInputStream();

        service.uploadObject(new ObjectStorageObjectUpload(
                "obk1", "/logs/a.txt", 10L, "text/plain"), "t_acme", 10L, in);

        verify(s3).uploadObject("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                "t-aaaa-logs", "logs/a.txt", "text/plain", 10L, in);
    }

    @Test
    void tenantsCanDeleteObjectsInTheirOwnBucket() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));

        service.deleteObject(new ObjectStorageObjectRef(
                null, "t_acme", "obk1", "logs/a.txt"), "t_acme");

        verify(s3).deleteObject("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                "t-aaaa-logs", "logs/a.txt");
    }

    @Test
    void writesObjectAuditWithTheAuthorizedBucketsScopeAndFullKey() throws Exception {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_acme", "t-aaaa-logs"));
        AuthContext auth = mock(AuthContext.class);
        AuditRecorder recorder = mock(AuditRecorder.class);
        ObjectStorageController controller = new ObjectStorageController(service);
        ReflectionTestUtils.setField(controller, "auth", auth);
        AspectJProxyFactory factory = new AspectJProxyFactory(controller);
        factory.addAspect(new AuditAspect(recorder, auth, new AuditTargetResolver()));
        ObjectStorageController audited = factory.getProxy();
        MockHttpServletRequest http = new MockHttpServletRequest("POST", "/object-storage/objects/upload");
        http.setContent(new byte[]{1});
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(http));
        try {
            String key = "logs/" + "x".repeat(260);
            audited.upload("obk1", "/" + key, 1L, null, null, http);
            audited.deleteObject(new ObjectStorageObjectRef("client-cluster", null, "obk1", key));
            when(auth.effectiveTenantId("t_other")).thenReturn("t_other");
            assertThatThrownBy(() -> audited.deleteObject(
                    new ObjectStorageObjectRef("client-cluster", "t_other", "obk1", key)))
                    .hasMessageContaining("无权");

            ArgumentCaptor<PlatformAuditLog> records = ArgumentCaptor.forClass(PlatformAuditLog.class);
            verify(recorder, Mockito.times(3)).record(records.capture());
            assertThat(records.getAllValues()).satisfiesExactly(
                    entry -> assertObjectAudit(entry, "object:upload", key),
                    entry -> assertObjectAudit(entry, "object:delete", key),
                    entry -> {
                        assertThat(entry.getResult()).isEqualTo("FAILED");
                        assertThat(entry.getClusterId()).isNull();
                        assertThat(entry.getTargetName()).isEqualTo(key);
                    });
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    private static void assertObjectAudit(PlatformAuditLog entry, String action, String key) {
        assertThat(entry.getResult()).isEqualTo("SUCCESS");
        assertThat(entry.getAction()).isEqualTo(action);
        assertThat(entry.getTenantId()).isEqualTo("t_acme");
        assertThat(entry.getClusterId()).isEqualTo("c1");
        assertThat(entry.getTargetName()).isEqualTo("t-aaaa-logs/" + key);
    }

    @Test
    void tenantsCannotDeleteObjectsInSomeoneElsesBucket() {
        when(buckets.selectById("obk1")).thenReturn(row("obk1", "t_beta", "t-bbbb-logs"));

        assertThatThrownBy(() -> service.deleteObject(
                new ObjectStorageObjectRef(null, "t_acme", "obk1", "a.txt"),
                "t_acme"))
                .hasMessageContaining("无权");
        verify(s3, never()).deleteObject(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void bucketStatsOnlyCountsBucketsTheTenantOwns() {
        // 桶名可猜（t-<租户短码>-<名字>）：前端传了别人的桶名也不查
        when(buckets.selectByTenant("c1", "t_acme"))
                .thenReturn(List.of(row("obk1", "t_acme", "t-aaaa-logs")));
        when(s3.bucketStats(anyString(), anyString(), any())).thenReturn(List.of());

        service.bucketStats("c1", "t_acme", List.of("t-aaaa-logs", "t-bbbb-evil"));

        verify(s3).bucketStats("c1",
                ComponentRecipeCatalog.seaweedS3InClusterEndpoint(),
                List.of("t-aaaa-logs"));
    }

    @Test
    void objectListingPassesTheDelimiterThroughSoTheConsoleCanDrillIntoFolders() {
        PlatformObjectBucket mine = row("obk1", "t_acme", "t-aaaa-logs");
        when(buckets.selectById("obk1")).thenReturn(mine);
        when(s3.listObjects(anyString(), anyString(), anyString(), any(), any(), any(), any()))
                .thenReturn(new ObjectListResultDTO(
                        Collections.emptyList(), List.of("logs/"), null));

        service.listObjects(new ObjectStorageObjectQuery(
                "c1", "t_acme", "obk1", "", null, 200, "/"), "t_acme");

        verify(s3).listObjects("c1", ComponentRecipeCatalog
                        .seaweedS3InClusterEndpoint(),
                "t-aaaa-logs", "", null, 200, "/");
    }

    @Test
    void quotaViewFallsBackToTheDefaultAndCountsUsage() {
        when(buckets.countActiveByTenant("c1", "t_acme")).thenReturn(3);
        ObjectStorageQuotaView view = service.quota("c1", "t_acme");
        assertThat(view.getUsed()).isEqualTo(3);
        assertThat(view.getMaxBuckets()).isEqualTo(properties.getDefaultMaxBuckets());
    }

    @Test
    void invalidBucketNamesAreRejectedBeforeTouchingS3() {
        assertThatThrownBy(() -> service.createBucket(
                new ObjectStorageCreateBucket("c1", "t_acme", "Bad_Name", null, null), "admin"))
                .hasMessageContaining("小写字母");
        verify(s3, never()).createBucket(anyString(), anyString(), anyString());
    }

    @Test
    void quotaMustBeProvidedWithATenant() {
        assertThatThrownBy(() -> service.quota("c1", null)).hasMessageContaining("指定租户");
        assertThatThrownBy(() -> service.listBuckets(" ", "t_acme")).hasMessageContaining("选择集群");
    }

    private static PlatformObjectBucket row(String id, String tenantId, String bucket) {
        PlatformObjectBucket b = new PlatformObjectBucket();
        b.setId(id);
        b.setClusterId("c1");
        b.setTenantId(tenantId);
        b.setBucket(bucket);
        b.setStatus("ACTIVE");
        return b;
    }

    private static PlatformObjectQuota quota(String tenantId, int max) {
        PlatformObjectQuota q = new PlatformObjectQuota();
        q.setClusterId("c1");
        q.setTenantId(tenantId);
        q.setMaxBuckets(max);
        return q;
    }

    /** 补偿前台账已由另一请求接管，或地址已切换，都不能按同名桶删除。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void quotaFailureRechecksOwnershipBeforeCompensation(boolean endpointChanged) {
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
        Mockito.doAnswer(call -> {
            if (endpointChanged) {
                when(clusters.objectStorageUrl("c1")).thenReturn("https://other.invalid");
            } else {
                when(buckets.selectActiveByBucket(anyString(), anyString()))
                        .thenReturn(row("other", "t_acme", "logs"));
            }
            throw new IllegalStateException("private-quota");
        }).when(s3).setBucketQuota(anyString(), anyString(), anyString(), anyLong());

        assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin"))
                .hasMessageContaining("核对").hasMessageNotContaining("已回滚");
        verify(s3, never()).deleteBucket(any(), any(), any());
        verify(buckets, never()).insert(any());
    }

    /** 建桶后存储地址变化时，不能向其他同名桶写配额或发起删除。 */
    @Test
    void changedEndpointBeforeQuotaStopsBothWrites() {
        when(clusters.objectStorageUrl("c1")).thenReturn("https://original.invalid", "https://other.invalid");
        when(s3.createBucket(anyString(), anyString(), anyString())).thenReturn(true);
        assertThatThrownBy(() -> service.createBucket(quotaRequest(), "admin"))
                .hasMessageContaining("核对").hasMessageNotContaining("已回滚");
        verify(s3, never()).setBucketQuota(any(), any(), any(), any());
        verify(s3, never()).deleteBucket(any(), any(), any());
        verify(buckets, never()).insert(any());
    }
}
