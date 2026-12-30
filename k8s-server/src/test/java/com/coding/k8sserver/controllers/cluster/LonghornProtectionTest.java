package com.coding.k8sserver.controllers.cluster;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ComponentInstallResultDTO;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.helm.FakeHelm;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.Secret;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.LONGHORN_FLAG;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.confirmUninstall;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.controller;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.deletionFlag;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.flag;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.longhornRequest;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.openedFlag;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.prepareLonghornUninstall;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.releaseSecret;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.storageNode;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.successfulDiskProbe;
import static com.coding.k8sserver.controllers.cluster.ComponentInstallControllerTest.successfulHelm;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 通过真实组件入口和本地 Kubernetes API 验证 Longhorn 重装、卸载以及补偿边界。 */
class LonghornProtectionTest {
    private static final String SECRETS = "/api/v1/namespaces/longhorn-system/secrets";
    private static final String MANAGER = "/apis/apps/v1/namespaces/longhorn-system/daemonsets/longhorn-manager";
    private static final String JOB = "/apis/batch/v1/namespaces/longhorn-system/jobs/longhorn-uninstall";
    private static final String LONGHORN = "/apis/longhorn.io/v1beta2/";
    private static final String NODES = "/api/v1/nodes";
    private static final String NODE = NODES + "/n1";
    private static final String PODS = "/api/v1/namespaces/kube-system/pods";
    private static final String SNAPSHOTS = "/apis/snapshot.storage.k8s.io/v1/";
    private static final LonghornPlan PLAN = new LonghornPlan(List.of("n1"), "/mnt/longhorn", 1, 10);
    private final HelmRunner helm = successfulHelm();
    private final ComponentInstallRequestDTO request = longhornRequest("UNINSTALL", Map.of());
    private KubernetesApiFixture api;
    private ComponentInstallController endpoint;

    @BeforeEach
    void prepare() throws IOException {
        api = new KubernetesApiFixture();
        prepareLonghornUninstall(api, false);
        endpoint = controller(helm, api.client);
    }

    @AfterEach
    void close() {
        api.close();
    }

    /** 页面单独检查和真正提交都要验证发布归属及节点磁盘，不能单凭卸载残留标签跳过空盘检查。 */
    @ParameterizedTest
    @CsvSource({"PREVIEW,absent,new", "INSTALL,absent,new", "PREVIEW,otherPath,new", "UPGRADE,otherPath,new",
            "UPGRADE,noDisk,new", "PREVIEW,uninstalled,new", "INSTALL,uninstalled,new",
            "PREVIEW,deployed,existing", "UPGRADE,deployed,existing", "INSTALL,failed,existing"})
    void diskProbeOnlyReusesTheManagedDisk(String action, String state, String expected) {
        api.get(NODES, items(storageNode("n1", true)));
        api.get(NODE, storageNode("n1", true));
        successfulDiskProbe(api);
        if ("absent".equals(state)) {
            api.get(SECRETS, items());
        } else if ("uninstalled".equals(state)) {
            // 保留历史时以最新修订为准，列表顺序或更早的失败记录不能使旧盘免检。
            api.get(SECRETS, items(releaseSecret(2, "uid2", "49", "uninstalled"), releaseSecret("uid1", "42", "failed")));
        } else if ("failed".equals(state)) {
            api.get(SECRETS, items(releaseSecret("uid1", "42", "failed")));
        }
        if (!"noDisk".equals(state)) {
            String path = "otherPath".equals(state) ? "/mnt/different" : PLAN.diskPath();
            api.get(LONGHORN + "namespaces/longhorn-system/nodes/n1", Map.of("metadata", Map.of("name", "n1"),
                    "spec", Map.of("disks", Map.of("disk-1", Map.of("path", path)))));
        }
        if ("PREVIEW".equals(action)) {
            LonghornPlan.Probe probe = new LonghornPlan.Probe("c1", PLAN, null, null);
            assertThat(endpoint.longhornPreflight(probe).getData().results().getFirst().passed()).isTrue();
        } else {
            // 在服务端预演处停止，核对真实提交路径生成的 Pod，无需执行安装。
            when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString()))
                    .thenReturn(new HelmResult(false, 1, null));
            ComponentInstallRequestDTO install = longhornRequest(action, Map.of("platformLonghorn", PLAN));
            assertThat(endpoint.apply(install).getData().getMessage()).contains("服务端预检失败");
        }
        Pod pod = api.client.getKubernetesSerialization().unmarshal(api.posted(PODS), Pod.class);
        assertThat(pod.getSpec().getContainers().getFirst().getCommand()).endsWith(PLAN.diskPath(), expected);
        assertThat(api.written("DELETE", PODS + "/disk-check")).isNotNull();
        assertThat(api.written("PATCH", NODE)).isNull();
    }

    /** 同名或带有正确平台标签的对象，也必须符合 Helm 存储格式和管理工作负载的归属。 */
    @ParameterizedTest
    @ValueSource(strings = {"type", "name", "version", "namespace", "managerNamespace", "managerOwner"})
    void misleadingReleaseMetadataBlocksPreview(String change) {
        Secret secret = object(releaseSecret("uid1", "42", "deployed"), Secret.class);
        switch (change) {
            case "type" -> secret.setType("Opaque");
            case "name" -> secret.getMetadata().setName("sh.helm.release.v1.platform-longhorn.v0");
            case "version" -> secret.getMetadata().getLabels().put("version", "2");
            case "namespace" -> secret.getMetadata().setNamespace("another");
            case "managerNamespace" -> manager("another", "Helm");
            case "managerOwner" -> manager(LonghornPlan.NS, "other");
            default -> throw new AssertionError(change);
        }
        api.get(SECRETS, items(secret));
        assertBlocked();
    }

    /** 已失败的首次安装允许清理，多个真实 Helm 历史版本及正确管理者也能通过。 */
    @Test
    void ownedHistoryAndMatchingManagerCanBeConfirmed() {
        api.get(SECRETS, items(releaseSecret("uid1", "42", "failed")));
        confirmUninstall(endpoint, request);
        manager(LonghornPlan.NS, "Helm");
        api.get(SECRETS, items(releaseSecret(2, "uid2", "53", "deployed"), releaseSecret("uid1", "42", "superseded")));
        confirmUninstall(endpoint, request);
        assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
    }

    private void manager(String namespace, String owner) {
        api.get(MANAGER, Map.of("metadata", Map.of("name", "longhorn-manager", "namespace", LonghornPlan.NS,
                "uid", "manager", "resourceVersion", "18", "labels", Map.of("app.kubernetes.io/managed-by", owner),
                "annotations", Map.of("meta.helm.sh/release-name", LonghornPlan.RELEASE,
                        "meta.helm.sh/release-namespace", namespace))));
    }

    /** 非布尔开关不得被当成关闭状态覆盖。 */
    @ParameterizedTest
    @ValueSource(strings = {"invalid", "TRUE", ""})
    void malformedFlagStopsReadOnlyPreview(String value) {
        api.get(LONGHORN_FLAG, flag("flag-uid", "7", value));
        assertBlocked();
    }

    /** 写入回执与最后一次读取不一致时，不能启动 Helm，也不能改回并发写入的版本。 */
    @ParameterizedTest
    @CsvSource({"flag-uid,9,false", "recreated,8,true", "flag-uid,9,true", "flag-uid,8,false"})
    void changedFlagAfterOpeningStopsHelm(String uid, String version, String value) {
        confirmUninstall(endpoint, request);
        api.afterWrite("PUT", LONGHORN_FLAG, () -> api.get(LONGHORN_FLAG, flag(uid, version, value)));
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("确认");
        verifyNoInteractions(helm);
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
    }

    /** 写请求可能已经落地，无法核实回执时应提示人工核查，不能凭猜测再写一次。 */
    @ParameterizedTest
    @ValueSource(strings = {"missing", "recreated", "unchanged", "disabled", "unreadable"})
    void uncertainFlagWriteRequiresInspection(String mode) {
        confirmUninstall(endpoint, request);
        Object reply = switch (mode) {
            case "missing" -> Map.of();
            case "recreated" -> flag("new", "8", "true");
            case "unchanged" -> flag("flag-uid", "7", "true");
            case "disabled" -> flag("flag-uid", "8", "false");
            case "unreadable" -> "private-response";
            default -> throw new AssertionError(mode);
        };
        api.write("PUT", LONGHORN_FLAG, 200, reply);
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("deleting-confirmation-flag").doesNotContain("private-");
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
        verifyNoInteractions(helm);
    }

    /** 明确的并发写入冲突不得重试开关，也不把现有值当成本次写入来补偿。 */
    @Test
    void flagUpdateConflictDoesNotRetryOrCompensate() {
        confirmUninstall(endpoint, request);
        AtomicInteger attempts = new AtomicInteger();
        api.afterAttempt("PUT", LONGHORN_FLAG, attempts::incrementAndGet);
        api.write("PUT", LONGHORN_FLAG, 409, Map.of("kind", "Status", "apiVersion", "v1", "code", 409,
                "reason", "Conflict", "message", "private-conflict"));
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).doesNotContain("private-");
        assertThat(attempts).hasValue(1);
        verifyNoInteractions(helm);
    }

    /** 失败补偿只允许关闭由本次更新打开的确切版本。 */
    @ParameterizedTest
    @CsvSource({"recreated,8", "flag-uid,9"})
    void failedHelmCannotUndoANewerOrRecreatedFlag(String uid, String version) {
        confirmUninstall(endpoint, request);
        when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
            api.get(LONGHORN_FLAG, flag(uid, version, "true"));
            return new HelmResult(false, 17, "private-helm");
        });
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.getMessage()).contains("退出码 17", "deleting-confirmation-flag").doesNotContain("private-");
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
    }

    /** 卸载窗口内节点被替换、改盘或标记被部分移除时保留现场。心跳更新不影响同一节点的正常清理。 */
    @ParameterizedTest
    @ValueSource(strings = {"recreated", "path", "partial", "incompleteSnapshot", "heartbeat"})
    void cleanupUsesPreHelmNodeIdentityAndFreshResourceVersion(String change) {
        Node before = object(storageNode("n1", true), Node.class);
        Node after = object(storageNode("n1", true), Node.class);
        after.getMetadata().setResourceVersion("12");
        switch (change) {
            case "recreated" -> after.getMetadata().setUid("replacement");
            case "path" -> after.getMetadata().getAnnotations().put(LonghornPlan.LABEL, "/mnt/other");
            case "partial" -> after.getMetadata().getLabels().remove("node.longhorn.io/create-default-disk");
            case "incompleteSnapshot" -> before.getMetadata().getAnnotations().clear();
            case "heartbeat" -> after.getMetadata().getLabels().put("unrelated", "keep");
            default -> throw new AssertionError(change);
        }
        api.get(NODES, items(before));
        api.get(NODE, before);
        api.write("PATCH", NODE, 200, storageNode("n1", false));
        confirmUninstall(endpoint, request);
        when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
            // 卸载完成时新增的另一个节点也有完整标记，但从未参加本次卸载。
            api.get(NODES, items(after, storageNode("n2", true)));
            api.get(NODE, after);
            api.get(NODES + "/n2", storageNode("n2", true));
            return new HelmResult(true, 0, "removed");
        });
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isTrue();
        if ("heartbeat".equals(change)) {
            assertThat(api.written("PATCH", NODE)).contains("remove", "12").doesNotContain("unrelated");
            assertThat(result.getMessage()).isNull();
        } else {
            assertThat(api.written("PATCH", NODE)).isNull();
            assertThat(result.getMessage()).contains("节点标记");
        }
        assertThat(api.written("PATCH", NODES + "/n2")).isNull();
    }

    /** 即便卷已经消失，仍需排除有数据处理活动或无法核实的独立资源。 */
    @ParameterizedTest
    @CsvSource({"engines,currentState,running", "sharemanagers,state,running",
            "backingimagedatasources,currentState,in-progress"})
    void orphanedDataResourcesStopUninstall(String plural, String field, String state) {
        api.get(LONGHORN + plural, items(Map.of("metadata", Map.of("namespace", "demo", "name", "leftover"),
                "spec", Map.of("volumeName", "removed"), "status", Map.of(field, state))));
        assertThat(assertBlocked()).contains("leftover");
    }

    /** 卷快照尚未生成内容时也能按快照类定位驱动，其他存储驱动的快照不受影响。 */
    @ParameterizedTest
    @ValueSource(strings = {"longhorn", "other", "unknown", "partial", "forbidden"})
    void pendingSnapshotUsesItsOwnClassAcrossNamespaces(String scenario) {
        snapshotApis();
        String driver = "other".equals(scenario) ? "other.example" : "driver.longhorn.io";
        api.get(SNAPSHOTS + "volumesnapshotclasses",
                items(Map.of("metadata", Map.of("name", "custom"), "driver", driver)));
        String name = "unknown".equals(scenario) ? "missing-class" : "custom";
        api.get(SNAPSHOTS + "volumesnapshots", items(snapshot(name)));
        if ("partial".equals(scenario)) {
            api.get(SNAPSHOTS + "volumesnapshots", Map.of("metadata", Map.of("continue", "more"), "items", List.of()));
        } else if ("forbidden".equals(scenario)) {
            api.forbid(SNAPSHOTS + "volumesnapshotclasses");
        }
        if ("other".equals(scenario)) {
            confirmUninstall(endpoint, request);
            return;
        }
        String reason = assertBlocked();
        if ("longhorn".equals(scenario)) {
            assertThat(reason).contains("demo/waiting");
        }
    }

    /** 打开开关后才出现的快照与其他新占用一样必须阻断并触发本次开关的补偿。 */
    @Test
    void newSnapshotAfterOpeningFlagStopsAndRestores() {
        snapshotApis();
        api.get(SNAPSHOTS + "volumesnapshotclasses",
                items(Map.of("metadata", Map.of("name", "custom"), "driver", "driver.longhorn.io")));
        confirmUninstall(endpoint, request);
        api.afterWrite("PUT", LONGHORN_FLAG, () -> {
            openedFlag(api);
            api.get(SNAPSHOTS + "volumesnapshots", items(snapshot("custom")));
        });
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.getMessage()).contains("demo/waiting").doesNotContain("deleting-confirmation-flag");
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"false\"", "\"resourceVersion\":\"8\"");
        verifyNoInteractions(helm);
    }

    /** 动态快照尚未设置类时，只有同一命名空间的源 PVC 和已知的其他驱动能排除 Longhorn。 */
    @ParameterizedTest
    @ValueSource(strings = {"otherDriver", "missingClass", "otherNamespace", "longhornAlias"})
    void classlessSnapshotUsesNamespacedSourceClaim(String scenario) {
        snapshotApis();
        String driver = "longhornAlias".equals(scenario) ? "driver.longhorn.io" : "other.example";
        api.get("/apis/storage.k8s.io/v1/storageclasses",
                items(Map.of("metadata", Map.of("name", "custom"), "provisioner", driver)));
        String namespace = "otherNamespace".equals(scenario) ? "another" : "demo";
        String type = "missingClass".equals(scenario) ? "missing" : "custom";
        api.get("/api/v1/persistentvolumeclaims", items(Map.of(
                "metadata", Map.of("namespace", namespace, "name", "source"),
                "spec", Map.of("storageClassName", type))));
        api.get(SNAPSHOTS + "volumesnapshots", items(Map.of("metadata", Map.of("namespace", "demo", "name", "pending"),
                "spec", Map.of("source", Map.of("persistentVolumeClaimName", "source")))));
        if ("otherDriver".equals(scenario)) {
            confirmUninstall(endpoint, request);
        } else {
            assertBlocked();
        }
    }

    /** 预置快照可能没有快照类。已有内容能够确认属于其他驱动时允许卸载，否则须先核实。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void snapshotWithoutClassNeedsVerifiableContent(boolean resolved) {
        snapshotApis();
        api.get(SNAPSHOTS + "volumesnapshots", items(Map.of("metadata", Map.of("namespace", "demo", "name", "prebound"),
                "spec", Map.of("source", Map.of("volumeSnapshotContentName", "source")))));
        if (resolved) {
            api.get(SNAPSHOTS + "volumesnapshotcontents", items(Map.of("metadata", Map.of("name", "source"),
                    "spec", Map.of("driver", "other.example"))));
            confirmUninstall(endpoint, request);
        } else {
            assertBlocked();
        }
    }

    private void snapshotApis() {
        String crds = "/apis/apiextensions.k8s.io/v1/customresourcedefinitions/";
        for (String plural : List.of("volumesnapshotcontents", "volumesnapshotclasses", "volumesnapshots")) {
            String name = plural + ".snapshot.storage.k8s.io";
            api.get(crds + name, Map.of("metadata", Map.of("name", name)));
            api.get(SNAPSHOTS + plural, items());
        }
    }

    private static Map<String, Object> snapshot(String className) {
        return Map.of("metadata", Map.of("namespace", "demo", "name", "waiting"),
                "spec", Map.of("volumeSnapshotClassName", className,
                        "source", Map.of("persistentVolumeClaimName", "old-claim")));
    }

    /** 只有已终止的卸载 Job 可重新预检。正在等待调度、重试或无法读取时不可覆盖旧钩子。 */
    @ParameterizedTest
    @ValueSource(strings = {"active", "pending", "retrying", "terminating", "unreadable", "Complete", "Failed"})
    void previousHookMustHaveStopped(String phase) {
        switch (phase) {
            case "active" -> job(Map.of("active", 1));
            case "pending" -> job(Map.of());
            case "retrying" -> job(Map.of("failed", 1));
            case "terminating" -> job(Map.of("terminating", 1,
                    "conditions", List.of(Map.of("type", "Failed", "status", "True"))));
            case "unreadable" -> api.forbid(JOB);
            case "Complete", "Failed" -> job(Map.of("conditions", List.of(Map.of("type", phase, "status", "True"))));
            default -> throw new AssertionError(phase);
        }
        if (List.of("Complete", "Failed").contains(phase)) {
            confirmUninstall(endpoint, request);
        } else {
            assertBlocked();
        }
    }

    /** 进程退出不等于删除钩子停止。在途或无法核实的结果必须保留标记与开关，禁止再次发起删除。 */
    @ParameterizedTest
    @ValueSource(strings = {"active", "unreadable", "timeout", "deadline", "noExit"})
    void ambiguousHookOutcomesPreserveEvidenceAndReportUnknown(String reason) {
        api.get(NODES, items(storageNode("n1", true)));
        api.get(NODE, storageNode("n1", true));
        confirmUninstall(endpoint, request);
        when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
            if ("active".equals(reason)) {
                job(Map.of("active", 1));
            } else if ("unreadable".equals(reason)) {
                api.forbid(JOB);
            }
            String output = switch (reason) {
                case "timeout" -> "Error: uninstall: timed out waiting for the condition";
                case "deadline" -> "Error: pre-delete hooks failed: context deadline exceeded";
                default -> "private-helm";
            };
            return new HelmResult(false, "noExit".equals(reason) ? -1 : 1, output);
        });
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.getReleases().getFirst().getStatus()).isEqualTo("UNKNOWN");
        assertThat(result.getMessage()).contains("longhorn-uninstall", "deleting-confirmation-flag")
                .doesNotContain("private-", "Error:");
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
        assertThat(api.written("PATCH", NODE)).isNull();
        if ("active".equals(reason)) {
            assertThat(endpoint.uninstallPreflight(request).getData().revision()).isNull();
        }
    }

    /** 使用实际 HelmRunner 及独立本地进程核对参数，进程等待必须长于 Chart 钩子的 900 秒时限。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void longhornOnlyExtendsTheUninstallHookBudget(boolean shortProcessLimit, @TempDir Path tmp) throws Exception {
        Path log = tmp.resolve("argv");
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        HelmRunner runner = new HelmRunner("helm", List.of(java, "-cp", cp, FakeHelm.class.getName()),
                Map.of("FAKE_HELM_LOG", log.toString(), "FAKE_HELM_SLEEP_MS", "100"), tmp,
                shortProcessLimit ? Duration.ofMillis(20) : Duration.ofMinutes(15));
        ComponentInstallController realRunner = controller(runner, api.client);
        confirmUninstall(realRunner, request);
        assertThat(realRunner.apply(request).getData().isSuccess()).isTrue();
        List<String> command = Files.readAllLines(log);
        assertThat(command).startsWith("uninstall", "platform-longhorn", "--namespace", "longhorn-system")
                .containsSubsequence("--timeout", "960s").doesNotContain("--no-hooks");
        assertThat(tmp).isDirectoryContaining(path -> path.equals(log)).isDirectoryNotContaining("glob:**.yaml");
    }

    /** 其他卸载先启动时不再调用 Helm，也不能在钩子仍运行时关闭删除开关。 */
    @Test
    void jobStartedWhileOpeningFlagCannotBeReplayed() {
        confirmUninstall(endpoint, request);
        api.afterWrite("PUT", LONGHORN_FLAG, () -> {
            api.get(LONGHORN_FLAG, deletionFlag(true));
            job(Map.of("active", 1));
        });
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains("longhorn-uninstall", "deleting-confirmation-flag");
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"true\"");
        verifyNoInteractions(helm);
    }

    /** 明确的失败终态与超时不同，应回退本次打开的开关，保留 Helm 退出码。 */
    @Test
    void terminalHookFailureRestoresTheExactFlagRevision() {
        confirmUninstall(endpoint, request);
        when(helm.uninstall(anyString(), anyString(), anyString(), any(Duration.class))).thenAnswer(call -> {
            job(Map.of("conditions", List.of(Map.of("type", "Failed", "status", "True"))));
            return new HelmResult(false, 23, "private-helm");
        });
        ComponentInstallResultDTO result = endpoint.apply(request).getData();
        assertThat(result.getReleases().getFirst().getStatus()).isEqualTo("FAILED");
        assertThat(result.getMessage()).contains("退出码 23").doesNotContain("private-", "deleting-confirmation-flag");
        assertThat(api.written("PUT", LONGHORN_FLAG)).contains("\"value\":\"false\"", "\"resourceVersion\":\"8\"");
    }

    private void job(Map<String, Object> status) {
        api.get(JOB, Map.of("kind", "Job", "apiVersion", "batch/v1", "metadata",
                Map.of("name", "longhorn-uninstall", "namespace", LonghornPlan.NS), "status", status));
    }

    /** 已复用磁盘完成预检后，如果发布在渲染期间被替换，必须退出本次安装。 */
    @Test
    void releaseReplacementAfterDiskCheckRequiresNewProbe() {
        successfulDiskProbe(api);
        api.get(NODES, items(storageNode("n1", true)));
        api.get(NODE, storageNode("n1", true));
        api.get(LONGHORN + "namespaces/longhorn-system/nodes/n1", Map.of("metadata", Map.of("name", "n1"),
                "spec", Map.of("disks", Map.of("disk-1", Map.of("path", PLAN.diskPath())))));
        when(helm.dryRunServer(anyString(), any(), any(), anyString(), anyString())).thenAnswer(call -> {
            api.get(SECRETS, items(releaseSecret("replacement", "61", "deployed")));
            return new HelmResult(true, 0, "");
        });
        ComponentInstallRequestDTO install = longhornRequest("UPGRADE", Map.of("platformLonghorn", PLAN));
        assertThat(endpoint.apply(install).getData().getMessage()).contains("发布已变化");
        assertThat(api.written("PATCH", NODE)).isNull();
    }

    /** Helm 返回失败或抛出业务异常时，查询发布与撤销标记再次出错都不能覆盖原始原因。 */
    @ParameterizedTest
    @CsvSource({"read,false", "read,true", "clear,false", "clear,true", "replaced,false"})
    void installCompensationPreservesTheOriginalFailure(String mode, boolean throwsFailure) {
        successfulDiskProbe(api);
        api.get(SECRETS, items());
        api.get(NODES, items(storageNode("n1", false)));
        api.get(NODE, storageNode("n1", false));
        api.write("PATCH", NODE, 200, storageNode("n1", true));
        AtomicInteger attempts = new AtomicInteger();
        api.afterAttempt("PATCH", NODE, attempts::incrementAndGet);
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
            Node current = object(storageNode("n1", true), Node.class);
            if ("read".equals(mode)) {
                api.forbid(SECRETS);
            } else if ("replaced".equals(mode)) {
                current.getMetadata().setUid("new-node");
            }
            api.get(NODE, current);
            api.write("PATCH", NODE, 403, Map.of("kind", "Status", "apiVersion", "v1", "code", 403,
                    "reason", "Forbidden", "message", "private-cleanup"));
            if (throwsFailure) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "原始发布失败");
            }
            return new HelmResult(false, 19, "private-helm");
        });
        ComponentInstallRequestDTO install = longhornRequest("INSTALL", Map.of("platformLonghorn", PLAN));
        ComponentInstallResultDTO result = endpoint.apply(install).getData();
        assertThat(result.isSuccess()).isFalse();
        assertThat(result.getMessage()).contains(throwsFailure ? "原始发布失败" : "退出码 19").doesNotContain("private-");
        assertThat(attempts).hasValue("clear".equals(mode) ? 2 : 1);
    }

    /** 首个节点无法清理时仍须补偿其余新增标记，失败摘要继续使用 Helm 的原始退出码。 */
    @Test
    void failedFirstCleanupDoesNotStrandTheNextNode() {
        successfulDiskProbe(api);
        LonghornPlan plan = new LonghornPlan(List.of("n1", "n2"), PLAN.diskPath(), 1, 10);
        api.get(SECRETS, items());
        api.get(NODES, items(storageNode("n1", false), storageNode("n2", false)));
        for (String name : plan.nodes()) {
            String path = NODES + "/" + name;
            api.get(path, storageNode(name, false));
            api.write("PATCH", path, 200, storageNode(name, true));
            api.afterWrite("PATCH", path, () -> api.get(path, storageNode(name, true)));
        }
        when(helm.apply(anyString(), any(), any(), anyString(), anyString(), anyMap())).thenAnswer(call -> {
            // 两个节点均已标记。撤回时第一个节点拒绝补丁，第二个节点仍可写。
            api.write("PATCH", NODE, 403, Map.of("kind", "Status", "apiVersion", "v1", "code", 403,
                    "reason", "Forbidden", "message", "private-cleanup"));
            api.write("PATCH", NODES + "/n2", 200, storageNode("n2", false));
            return new HelmResult(false, 19, "private-helm");
        });
        ComponentInstallRequestDTO install = longhornRequest("INSTALL", Map.of("platformLonghorn", plan));
        ComponentInstallResultDTO result = endpoint.apply(install).getData();
        assertThat(result.getMessage()).contains("退出码 19").doesNotContain("private-");
        assertThat(api.written("PATCH", NODE)).contains("remove");
        assertThat(api.written("PATCH", NODES + "/n2")).contains("remove");
    }

    private String assertBlocked() {
        ComponentUninstallCheck result = endpoint.uninstallPreflight(request).getData();
        assertThat(result.revision()).isNull();
        assertThat(result.blockReason()).isNotBlank().doesNotContain("private-", "http://");
        assertThat(api.written("PUT", LONGHORN_FLAG)).isNull();
        verifyNoInteractions(helm);
        return result.blockReason();
    }

    private static Map<String, Object> items(Object... items) {
        return Map.of("items", List.of(items));
    }

    private <T> T object(Map<String, Object> values, Class<T> type) {
        String json = api.client.getKubernetesSerialization().asJson(values);
        return api.client.getKubernetesSerialization().unmarshal(json, type);
    }
}
