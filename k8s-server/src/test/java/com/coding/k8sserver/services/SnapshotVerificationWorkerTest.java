package com.coding.k8sserver.services;

import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.auth.PlatformUserMapper;
import com.coding.data.mapper.auth.PlatformUserRoleMapper;
import com.coding.data.mapper.auth.PlatformUserTenantRoleMapper;
import com.coding.data.mapper.k8s.SnapshotAutomationMapper;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.auth.PlatformUser;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.snapshot.SnapshotAutomationOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedConstruction;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 用真实调度逻辑检查验证超时、重试、权限和清理状态，集群交互由测试替身提供。 */
class SnapshotVerificationWorkerTest {
    private static final long TIMEOUT = 1_200_000L;
    private static final String VOLUME = "/api/v1/namespaces/demo/persistentvolumeclaims/sv-run";
    private static final String POD = "/api/v1/namespaces/demo/pods/sv-run";
    private final SnapshotAutomationMapper rows = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final PlatformTenantMapper tenants = mock();
    private final PlatformUserMapper users = mock();
    private final PlatformUserTenantRoleMapper roles = mock();
    private final PlatformPermissionMapper permissions = mock();
    private final KubernetesClientFactory clients = mock();
    private final SnapshotAutomationWorker worker = new SnapshotAutomationWorker(rows, allocations, tenants,
            clients, null, users, mock(PlatformUserRoleMapper.class), roles, permissions, "image");
    private final SnapshotRun run = new SnapshotRun();

    @BeforeEach
    void authorizedRun() {
        run.setId("run");
        run.setOwnerName("member");
        run.setKind("VERIFY");
        run.setState("PENDING");
        run.setAllocationId("allocation");
        run.setNamespaceUid("original");
        run.setSnapshotName("backup");
        when(rows.lockRun("run")).thenReturn(run);

        PlatformTenantNamespace allocation = new PlatformTenantNamespace();
        allocation.setTenantId("tenant");
        allocation.setLifecycle("ACTIVE");
        allocation.setClusterId("cluster");
        allocation.setNamespace("demo");
        allocation.setNamespaceUid("original");
        when(allocations.lock("allocation")).thenReturn(allocation);
        PlatformTenant tenant = new PlatformTenant();
        tenant.setStatus((byte) 1);
        when(tenants.selectByPrimaryKey("tenant")).thenReturn(tenant);
        PlatformUser user = new PlatformUser();
        user.setId("user");
        user.setStatus((byte) 1);
        when(users.selectByUsername("member")).thenReturn(user);
        when(roles.activeMember("user", "tenant")).thenReturn(true);
        when(roles.selectRoleIdsByUserAndTenant("user", "tenant")).thenReturn(List.of("role"));
        when(permissions.selectPermissionCodesByRoleIds(List.of("role"))).thenReturn(List.of("tenant:volumesnapshot:verify"));

        KubernetesClient admin = mock(RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("cluster")).thenReturn(admin);
        KubernetesClient tenantClient = mock();
        when(clients.getTenantClient("cluster", "tenant")).thenReturn(tenantClient);
        Resource<Namespace> current = mock();
        when(admin.namespaces().withName("demo")).thenReturn(current);
        when(current.get()).thenReturn(new NamespaceBuilder().withNewMetadata().withUid("original").endMetadata().build());
    }

    /** 存储类校验的已知失败保留排查方向，驱动和类名不从异常正文中透传。 */
    @Test
    void knownStorageErrorsKeepTheirMeaningWithoutRawIdentifiers() {
        assertThat(SnapshotAutomationWorker.shortMessage(new IllegalStateException(
                "存储类 private 与快照驱动不匹配，请检查快照类配置"))).contains("驱动不匹配").doesNotContain("private");
        assertThat(SnapshotAutomationWorker.shortMessage(new IllegalStateException("未找到存储类 private")))
                .contains("存储类").doesNotContain("private");
    }

    @Test
    void unexpectedTransientErrorKeepsTheTaskWaiting() {
        try (MockedConstruction<SnapshotAutomationOperations> operations = mockConstruction(
                SnapshotAutomationOperations.class, (ops, context) -> when(ops.verify(run, "image", false))
                        .thenThrow(new RuntimeException("private transport diagnostic")))) {
            worker.advance("run", 1L);
            assertThat(operations.constructed()).hasSize(1);
            assertThat(run.getState()).isEqualTo("PENDING");
            assertThat(run.getMessage()).contains("等待").doesNotContain("失败", "private");
            assertThat(run.isCleanupPending()).isFalse();
        }
    }

    @Test
    void clusterErrorsStayPrivateAndRetainTheOriginalRetryPolicy() {
        try (MockedConstruction<SnapshotAutomationOperations> operations = mockConstruction(
                SnapshotAutomationOperations.class, (ops, context) -> {
                    int status = context.getCount() == 1 ? 503 : 403;
                    when(ops.verify(run, "image", false)).thenThrow(
                            new KubernetesClientException("private upstream diagnostic", status, null));
                })) {
            worker.advance("run", 1L);
            assertThat(run.getState()).isEqualTo("PENDING");
            assertThat(run.isCleanupPending()).isFalse();
            assertThat(run.getMessage()).contains("集群").doesNotContain("private");
            worker.advance("run", 2L);
            assertThat(operations.constructed()).hasSize(2);
        }
        assertThat(run.getState()).isEqualTo("FAILED");
        assertThat(run.getMessage()).contains("权限").doesNotContain("private");
        assertThat(run.isCleanupPending()).isTrue();
        verify(rows, times(2)).progress(run);
    }

    @Test
    void unrecognizedFailureIsNotAPublicBusinessMessage() {
        when(clients.getTenantClient("cluster", "tenant")).thenThrow(
                new IllegalStateException("private detail\nstack trace " + "x".repeat(1500)));
        worker.advance("run", 1L);
        assertThat(run.getState()).isEqualTo("FAILED");
        assertThat(run.getMessage()).isNotBlank().hasSizeLessThan(100).doesNotContain("private", "stack trace");
        assertThat(run.isCleanupPending()).isTrue();
    }

    @Test
    void finalObservationCanStillSucceedAndRequestsCleanup() {
        try (MockedConstruction<SnapshotAutomationOperations> operations = mockConstruction(
                SnapshotAutomationOperations.class, (ops, context) -> when(ops.verify(run, "image", true)).thenReturn(true))) {
            worker.advance("run", TIMEOUT);
            verify(operations.constructed().getFirst()).verify(run, "image", true);
        }
        assertThat(run.getState()).isEqualTo("SUCCEEDED");
        assertThat(run.isCleanupPending()).isTrue();
        assertThat(run.getFinishedAt()).isEqualTo(TIMEOUT);
    }

    /** 分开模拟观察端和租户端，只有对应身份可以读取当前阶段需要的资源。 */
    private void prepareCluster(KubernetesApiFixture admin, KubernetesApiFixture tenant, String phase) {
        run.setSnapshotUid("source");
        run.setPvcUid("claim");
        when(clients.getAdminClient("cluster")).thenReturn(admin.client);
        when(clients.getTenantClient("cluster", "tenant")).thenReturn(tenant.client);
        admin.get("/api/v1/namespaces/demo", new NamespaceBuilder().withNewMetadata()
                .withName("demo").withUid("original").endMetadata().build());
        tenant.get("/apis/snapshot.storage.k8s.io/v1/namespaces/demo/volumesnapshots/backup", Map.of(
                "kind", "VolumeSnapshot", "apiVersion", "snapshot.storage.k8s.io/v1",
                "metadata", Map.of("namespace", "demo", "name", "backup", "uid", "source"),
                "status", Map.of("readyToUse", true, "boundVolumeSnapshotContentName", "content")));
        admin.get("/apis/snapshot.storage.k8s.io/v1/volumesnapshotcontents/content", Map.of(
                "kind", "VolumeSnapshotContent", "apiVersion", "snapshot.storage.k8s.io/v1",
                "metadata", Map.of("name", "content"),
                "spec", Map.of("sourceVolumeMode", "Filesystem", "driver", "external.csi",
                        "volumeSnapshotRef", Map.of("namespace", "demo", "name", "backup", "uid", "source"))));
        Map<String, Object> claim = Map.of("kind", "PersistentVolumeClaim", "apiVersion", "v1",
                "metadata", metadata("claim", "17"), "status", Map.of("phase", phase),
                "spec", Map.of("dataSource", Map.of("kind", "VolumeSnapshot",
                        "apiGroup", "snapshot.storage.k8s.io", "name", "backup")));
        tenant.get(VOLUME, claim);
        admin.get(VOLUME, claim);
        admin.write("DELETE", VOLUME, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
    }

    private Map<String, Object> metadata(String uid, String version) {
        return Map.of("namespace", "demo", "name", "sv-run", "uid", uid, "resourceVersion", version,
                "labels", Map.of("platform.coding.com/snapshot-run", run.getId()));
    }

    @Test
    void lostVolumeFailsWithoutCreatingPodAndIsCleanedByOriginalIdentity() throws IOException {
        try (KubernetesApiFixture admin = new KubernetesApiFixture();
             KubernetesApiFixture tenant = new KubernetesApiFixture()) {
            prepareCluster(admin, tenant, "Lost");
            run.setPodCursor("43");
            worker.advance("run", 1L);
            assertThat(run.getState()).isEqualTo("FAILED");
            assertThat(run.getMessage()).contains("PVC", "Lost");
            assertThat(run.isCleanupPending()).isTrue();
            assertThat(tenant.posted("/api/v1/namespaces/demo/pods")).isNull();
            worker.advance("run", 2L);
            assertThat(admin.written("DELETE", VOLUME)).contains("\"resourceVersion\":\"17\"");
            assertThat(tenant.written("DELETE", VOLUME)).isNull();
        }
    }

    /** 成功和误挂载都执行同样的回收顺序，先观察 Pod 消失，才能删除原 PVC。 */
    @ParameterizedTest
    @ValueSource(strings = {"/restore", "/other"})
    void validatesTheActualReaderAndWaitsForDeletionBeforeRemovingClaim(String mountPath) throws IOException {
        try (KubernetesApiFixture admin = new KubernetesApiFixture();
             KubernetesApiFixture tenant = new KubernetesApiFixture()) {
            prepareCluster(admin, tenant, "Bound");
            run.setPodUid("reader");
            Map<String, Object> reader = Map.of("name", "reader", "image", "image",
                    "command", List.of("sh", "-ec", "ls -A /restore >/dev/null"),
                    "volumeMounts", List.of(Map.of("name", "restored", "readOnly", true, "mountPath", mountPath)));
            Map<String, Object> volume = Map.of("name", "restored", "persistentVolumeClaim",
                    Map.of("claimName", "sv-run", "readOnly", true));
            Map<String, Object> pod = Map.of("kind", "Pod", "apiVersion", "v1", "metadata", metadata("reader", "18"),
                    "spec", Map.of("automountServiceAccountToken", false, "containers", List.of(reader),
                            "volumes", List.of(volume)),
                    "status", Map.of("phase", "Succeeded", "containerStatuses", List.of(
                            Map.of("name", "reader", "state", Map.of("terminated", Map.of("exitCode", 0))))));
            tenant.get(POD, pod);
            admin.get(POD, pod);
            admin.write("DELETE", POD, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
            worker.advance("run", 1L);
            boolean expected = "/restore".equals(mountPath);
            assertThat(run.getState()).isEqualTo(expected ? "SUCCEEDED" : "FAILED");
            assertThat(run.getMessage()).contains(expected ? "读取目录" : "挂载或读取命令");
            String outcome = run.getMessage();
            assertThat(run.isCleanupPending()).isTrue();
            worker.advance("run", 2L);
            assertThat(admin.written("DELETE", POD)).contains("\"resourceVersion\":\"18\"");
            assertThat(admin.written("DELETE", VOLUME)).isNull();
            assertThat(tenant.written("DELETE", POD)).isNull();
            admin.absent(POD);
            worker.advance("run", 3L);
            assertThat(admin.written("DELETE", VOLUME)).contains("\"resourceVersion\":\"17\"");
            assertThat(run.isCleanupPending()).isTrue();
            admin.absent(VOLUME);
            worker.advance("run", 4L);
            assertThat(run.isCleanupPending()).isFalse();
            assertThat(run.getMessage()).isEqualTo(outcome);
            verify(rows, times(4)).progress(run);
        }
    }

    @Test
    void timeoutDoesNotAppendAnOldDiagnosticFromAnEarlierTick() {
        run.setMessage("private registry detail");
        try (MockedConstruction<SnapshotAutomationOperations> operations = mockConstruction(SnapshotAutomationOperations.class)) {
            worker.advance("run", TIMEOUT);
            verify(operations.constructed().getFirst()).verify(run, "image", true);
        }
        assertThat(run.getState()).isEqualTo("FAILED");
        assertThat(run.getMessage()).contains("超时").doesNotContain("private");
        assertThat(run.isCleanupPending()).isTrue();
    }

    @Test
    void cleanupFailureRetainsExitCodeAndDistinguishesRetryFromOperatorReview() {
        run.setState("FAILED");
        run.setCleanupPending(true);
        run.setMessage("验证容器读取失败，退出码 37");
        try (MockedConstruction<SnapshotAutomationOperations> operations = mockConstruction(
                SnapshotAutomationOperations.class, (ops, context) -> {
                    RuntimeException failure = context.getCount() == 1
                            ? new KubernetesClientException("private cleanup detail", 503, null)
                            : new SnapshotAutomationOperations.UnprovenIdentity("private object data");
                    when(ops.cleanup(run)).thenThrow(failure);
                })) {
            worker.advance("run", 1L);
            assertThat(run.getMessage()).contains("退出码 37", "清理待重试").doesNotContain("private");
            assertThat(run.isCleanupPending()).isTrue();
            worker.advance("run", 2L);
            assertThat(operations.constructed()).hasSize(2);
        }
        assertThat(run.getMessage()).contains("退出码 37", "人工核对").doesNotContain("private", "待重试");
        assertThat(run.isCleanupPending()).isFalse();
        assertThat(run.getState()).isEqualTo("FAILED");
    }
}
