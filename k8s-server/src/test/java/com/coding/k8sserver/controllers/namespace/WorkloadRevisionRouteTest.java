package com.coding.k8sserver.controllers.namespace;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import com.coding.k8score.factory.KubernetesOperationsFactory;
import com.coding.k8score.operations.workload.WorkloadOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import com.coding.k8sserver.components.ManagedResourceGuard;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.ResourceAccessResolver.AccessContext;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.configs.GlobalExceptionHandler;
import com.coding.k8sserver.services.BusinessCredentials;
import com.coding.k8sserver.services.WorkloadGpuService;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.OwnerReference;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpecBuilder;
import io.fabric8.kubernetes.api.model.apps.ControllerRevision;
import io.fabric8.kubernetes.api.model.apps.ControllerRevisionBuilder;
import io.fabric8.kubernetes.api.model.apps.ControllerRevisionListBuilder;
import io.fabric8.kubernetes.api.model.apps.DaemonSetBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSet;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetBuilder;
import io.fabric8.kubernetes.api.model.apps.ReplicaSetListBuilder;
import io.fabric8.kubernetes.api.model.apps.StatefulSetBuilder;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 从执行面 HTTP 入口经实际 Fabric8 客户端验证历史归属，所有集群请求只发往本地模拟服务。 */
class WorkloadRevisionRouteTest {
    private static final String BASE = "/apis/apps/v1/namespaces/team/";
    private static final String DEPLOYMENT = "Deployment";
    private static final String STATEFUL_SET = "StatefulSet";
    private static final String DAEMON_SET = "DaemonSet";
    private static final String UID = "current-uid";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final ResourceAccessResolver access = mock();
    private final KubernetesOperationsFactory factory = mock();
    private final TenantSchedulingGuard scheduling = mock();
    private final WorkloadGpuService gpu = mock();
    private final BusinessCredentials credentials = mock();
    private final AtomicInteger writes = new AtomicInteger();
    private KubernetesApiFixture api;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws Exception {
        api = new KubernetesApiFixture();
        when(access.resolveNamespacedAccess("tenant", "cluster", "team"))
                .thenReturn(new AccessContext("tenant", false));
        when(factory.getWorkloadOperation("cluster", "tenant", false))
                .thenReturn(new WorkloadOperations(api.client, new WorkloadConverter()));
        WorkloadController controller = new WorkloadController(factory, access, gpu, scheduling, credentials);
        ReflectionTestUtils.setField(controller, "managedResourceGuard", new ManagedResourceGuard("platform-system"));
        mvc = MockMvcBuilders.standaloneSetup(controller).setControllerAdvice(new GlobalExceptionHandler()).build();
        for (String kind : List.of(DEPLOYMENT, STATEFUL_SET, DAEMON_SET)) {
            api.afterAttempt("PATCH", path(kind), writes::incrementAndGet);
        }
    }

    @AfterEach
    void close() {
        api.close();
    }

    /** 同名资源并存，其他类型和旧 UID 的记录均不能挤掉目标，写回只触及选定对象。 */
    @ParameterizedTest
    @ValueSource(strings = {DEPLOYMENT, STATEFUL_SET, DAEMON_SET})
    void onlyMatchingKindAndUidReachTheSelectedWorkload(String kind) throws Exception {
        for (String other : List.of(DEPLOYMENT, STATEFUL_SET, DAEMON_SET)) {
            live(other, other.equals(kind) ? UID : "other-" + other, !other.equals(kind));
        }
        history(kind, version(kind, "old", "stale"), version(kind, UID, "selected"));

        revisions(kind, UID).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].images[0]").value("selected"));
        rollback(kind, UID).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.uid").value(UID));
        assertThat(writes.get()).isOne();
        JsonNode patch = JSON.readTree(api.written("PATCH", path(kind)));
        assertThat(patch.at("/metadata/uid").asString()).isEqualTo(UID);
        assertThat(patch.at("/spec/template/spec/containers/0/image").asString()).isEqualTo("selected");
        assertThat(patch.at("/spec/template/spec/automountServiceAccountToken").asBoolean()).isFalse();
        assertThat(patch.at("/spec/template/metadata/labels/app").asString()).isEqualTo("web");
        assertThat(patch.at("/spec/template/metadata/labels/pod-template-hash").isMissingNode()).isTrue();
        verify(credentials).namespaceScope("cluster", "tenant");
        verify(gpu).validateUpdate(eq("cluster"), any(), any());
    }

    /** 反转不同控制器的排列顺序，列表与回滚都必须只取目标控制器的模板。 */
    @ParameterizedTest
    @ValueSource(strings = {STATEFUL_SET, DAEMON_SET})
    void sameNameAndRevisionCannotCrossControllerKinds(String kind) throws Exception {
        String other = STATEFUL_SET.equals(kind) ? DAEMON_SET : STATEFUL_SET;
        live(kind, UID, false);
        // 单独隔离类型条件，错误类型即使引用同一 UID 也不能通过。
        HasMetadata foreign = version(other, UID, "foreign");
        HasMetadata target = version(kind, UID, "selected");
        history(kind, target, foreign);
        revisions(kind, UID).andExpect(jsonPath("$.data[0].images[0]").value("selected"));
        history(kind, foreign, target);
        rollback(kind, UID).andExpect(jsonPath("$.code").value(200));
        assertThat(api.written("PATCH", path(kind))).contains("selected").doesNotContain("foreign");
    }

    /** 同名重建、缺失 UID 和非控制器引用都没有可用历史，找不到版本时不得写入。 */
    @ParameterizedTest
    @ValueSource(strings = {DEPLOYMENT, STATEFUL_SET, DAEMON_SET})
    void orphanedOrUnverifiableHistoryIsExcluded(String kind) throws Exception {
        live(kind, UID, false);
        HasMetadata nonController = version(kind, UID, "uncontrolled");
        nonController.getMetadata().getOwnerReferences().getFirst().setController(false);
        history(kind, version(kind, "old", "stale"), version(kind, null, "absent"),
                version(kind, " ", "blank"), nonController);
        revisions(kind, UID).andExpect(jsonPath("$.data.length()").value(0));
        rollback(kind, UID).andExpect(jsonPath("$.code").value(10002));
        assertThat(writes.get()).isZero();
    }

    /** 同一个属主有三个重号记录时，不能删掉前两个后又接纳第三个。保留其他唯一版本。 */
    @ParameterizedTest
    @ValueSource(strings = {DEPLOYMENT, STATEFUL_SET, DAEMON_SET})
    void duplicateRevisionIsNeverAnActionableVersion(String kind) throws Exception {
        live(kind, UID, false);
        history(kind, version(kind, UID, "one"), version(kind, UID, "two"),
                version(kind, UID, "three"), version(kind, UID, "unique", 3L));
        revisions(kind, UID).andExpect(jsonPath("$.data.length()").value(1))
                .andExpect(jsonPath("$.data[0].revision").value(3));
        rollback(kind, UID).andExpect(jsonPath("$.code").value(10002));
        assertThat(writes.get()).isZero();
    }

    /** 弹窗打开后同名工作负载被重建，即便新对象也有版本 2，旧请求不能回滚它。 */
    @ParameterizedTest
    @ValueSource(strings = {DEPLOYMENT, STATEFUL_SET, DAEMON_SET})
    void replacementBetweenListAndRollbackIsRejected(String kind) throws Exception {
        live(kind, UID, false);
        history(kind, version(kind, UID, "first"));
        revisions(kind, UID).andExpect(jsonPath("$.data[0].images[0]").value("first"));
        live(kind, "replacement", false);
        history(kind, version(kind, "replacement", "second"));
        rollback(kind, UID).andExpect(jsonPath("$.code").value(10002))
                .andExpect(jsonPath("$.msg").value(containsString("刷新")));
        revisions(kind, UID).andExpect(jsonPath("$.code").value(10002));
        assertThat(writes.get()).isZero();
        verifyNoInteractions(gpu);
    }

    /** 同名的普通 Deployment 不得替代受管的 StatefulSet 通过保护检查。 */
    @Test
    void managedCheckUsesTheExactRollbackTarget() throws Exception {
        live(DEPLOYMENT, "other", false);
        live(STATEFUL_SET, UID, true);
        history(DEPLOYMENT, version(DEPLOYMENT, "other", "other"));
        history(STATEFUL_SET, version(STATEFUL_SET, UID, "managed"));
        rollback(STATEFUL_SET, UID).andExpect(jsonPath("$.code")
                .value(EnumResponseType.RESOURCE_MANAGED_BY_PLATFORM.getCode()));
        verifyNoInteractions(gpu);
        assertThat(writes.get()).isZero();
    }

    /** 请求中的类型已消失时，另一个同名工作负载不能顶替它。 */
    @Test
    void noFallbackWhenKindIsMissing() throws Exception {
        live(DEPLOYMENT, "other", false);
        history(DEPLOYMENT, version(DEPLOYMENT, "other", "other"));
        revisions(DAEMON_SET, UID).andExpect(jsonPath("$.code").value(10002));
        rollback(DAEMON_SET, UID).andExpect(jsonPath("$.code").value(10002));
        assertThat(writes.get()).isZero();
    }

    /** 租户没有命名空间权限时不创建客户端，历史列表和回滚都不能读取集群。 */
    @Test
    void accessIsRequiredBeforeEitherOperation() throws Exception {
        doThrow(new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE))
                .when(access).resolveNamespacedAccess("tenant", "cluster", "team");
        revisions(DAEMON_SET, UID).andExpect(jsonPath("$.code").value(10008));
        rollback(DAEMON_SET, UID).andExpect(jsonPath("$.code").value(10008));
        verifyNoInteractions(factory, credentials, scheduling, gpu);
        assertThat(writes.get()).isZero();
    }

    /** 请求不能依赖 API 的预校验。空 UID 或未知类型直接拒绝，也不能跨类型猜测。 */
    @ParameterizedTest
    @ValueSource(strings = {"", "job"})
    void incompleteOrUnsupportedIdentityCannotWrite(String kind) throws Exception {
        live(DEPLOYMENT, UID, false);
        history(DEPLOYMENT, version(DEPLOYMENT, UID, "old"));
        String targetKind = kind.isEmpty() ? DEPLOYMENT : kind;
        String targetUid = kind.isEmpty() ? " " : UID;
        revisions(targetKind, targetUid).andExpect(jsonPath("$.code").value(1004));
        rollback(targetKind, targetUid).andExpect(jsonPath("$.code").value(1004));
        assertThat(writes.get()).isZero();
    }

    /** 已经匹配历史时，调度策略仍可拒绝所选模板。 */
    @Test
    void schedulingDenialStillPreventsApply() throws Exception {
        live(DAEMON_SET, UID, false);
        history(DAEMON_SET, version(DAEMON_SET, UID, "unsafe"));
        doThrow(new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED))
                .when(scheduling).enforce(eq("cluster"), any());
        rollback(DAEMON_SET, UID).andExpect(jsonPath("$.code").value(10019));
        verifyNoInteractions(gpu);
        assertThat(writes.get()).isZero();
    }

    /** 平台代管已分配的空间时用管理端客户端，Pod 凭据检查不能冒用所属租户的身份。 */
    @Test
    void adminUsesResolvedCredentialsAndKeepsNamespaceOwner() throws Exception {
        when(access.resolveNamespacedAccess(null, "cluster", "team"))
                .thenReturn(new AccessContext("owner", true));
        when(factory.getWorkloadOperation("cluster", "owner", true))
                .thenReturn(new WorkloadOperations(api.client, new WorkloadConverter()));
        live(STATEFUL_SET, UID, false);
        history(STATEFUL_SET, version(STATEFUL_SET, UID, "selected"));
        mvc.perform(post("/workloads/web/rollback").param("clusterId", "cluster")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"namespace":"team","kind":"statefulset","uid":"current-uid","revision":2}
                        """))
                .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.tenantId").value("owner"));
        verify(factory).getWorkloadOperation("cluster", "owner", true);
        verify(credentials).namespaceScope("cluster", null);
        assertThat(writes.get()).isOne();
    }

    /** 未带身份的旧表单和空版本号不能进入回滚逻辑。 */
    @Test
    void incompleteRequestIsRejectedWithoutClusterWrites() throws Exception {
        mvc.perform(get("/workloads/web/revisions").param("clusterId", "cluster").param("tenantId", "tenant")
                        .param("namespace", "team").param("kind", "deployment"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(1005));
        mvc.perform(post("/workloads/web/rollback").param("clusterId", "cluster").param("tenantId", "tenant")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"namespace":"team","revision":2}
                        """))
                .andExpect(jsonPath("$.code").value(1004));
        mvc.perform(post("/workloads/web/rollback").param("clusterId", "cluster").param("tenantId", "tenant")
                        .contentType(MediaType.APPLICATION_JSON).content("""
                        {"namespace":"team","kind":"deployment","uid":"current-uid"}
                        """))
                .andExpect(jsonPath("$.code").value(1004));
        assertThat(writes.get()).isZero();
    }

    /** 线上对象缺少 UID 时不能仅凭类别和名称选取历史。 */
    @Test
    void missingLiveUidCannotMatchHistory() throws Exception {
        live(DEPLOYMENT, null, false);
        history(DEPLOYMENT, version(DEPLOYMENT, UID, "selected"));
        revisions(DEPLOYMENT, UID).andExpect(jsonPath("$.code").value(10002));
        rollback(DEPLOYMENT, UID).andExpect(jsonPath("$.code").value(10002));
        assertThat(writes.get()).isZero();
    }

    /** 目标存在但无权读取历史时保留集群错误，不能当成空列表或版本不存在。 */
    @Test
    void clusterReadDenialCannotTurnIntoMissingVersion() throws Exception {
        live(STATEFUL_SET, UID, false);
        api.forbid(BASE + "controllerrevisions");
        revisions(STATEFUL_SET, UID).andExpect(jsonPath("$.code").value(EnumResponseType.ERROR.getCode()));
        rollback(STATEFUL_SET, UID).andExpect(jsonPath("$.code").value(EnumResponseType.ERROR.getCode()));
        verifyNoInteractions(gpu, credentials);
        assertThat(writes.get()).isZero();
    }

    private ResultActions revisions(String kind, String uid) throws Exception {
        return mvc.perform(get("/workloads/web/revisions").param("clusterId", "cluster").param("tenantId", "tenant")
                        .param("namespace", "team").param("kind", kind.toLowerCase(Locale.ROOT)).param("uid", uid))
                .andExpect(status().isOk());
    }

    private ResultActions rollback(String kind, String uid) throws Exception {
        Map<String, Object> body = Map.of("namespace", "team", "kind", kind.toLowerCase(Locale.ROOT),
                "uid", uid, "revision", 2);
        return mvc.perform(post("/workloads/web/rollback").param("clusterId", "cluster").param("tenantId", "tenant")
                        .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsBytes(body)))
                .andExpect(status().isOk());
    }

    private static String path(String kind) {
        return BASE + kind.toLowerCase(Locale.ROOT) + "s/web";
    }

    private void live(String kind, String uid, boolean managed) {
        ObjectMeta meta = new ObjectMetaBuilder().withName("web").withNamespace("team").withUid(uid).build();
        if (managed) {
            meta.setLabels(Map.of("platform.coding/managed-by", "component"));
        }
        PodTemplateSpec tpl = template("live");
        HasMetadata workload = switch (kind) {
            case DEPLOYMENT -> new DeploymentBuilder().withMetadata(meta)
                    .withNewSpec().withReplicas(3).withTemplate(tpl).endSpec().build();
            case STATEFUL_SET -> new StatefulSetBuilder().withMetadata(meta)
                    .withNewSpec().withReplicas(3).withTemplate(tpl).endSpec().build();
            case DAEMON_SET -> new DaemonSetBuilder().withMetadata(meta)
                    .withNewSpec().withTemplate(tpl).endSpec().build();
            default -> throw new AssertionError(kind);
        };
        api.get(path(kind), workload);
        api.write("PATCH", path(kind), 200, workload);
    }

    private static PodTemplateSpec template(String image) {
        return new PodTemplateSpecBuilder().withNewMetadata().addToLabels("app", "web").endMetadata()
                .withNewSpec().addNewContainer().withName("app").withImage(image).endContainer().endSpec().build();
    }

    private static HasMetadata version(String kind, String uid, String image) {
        return version(kind, uid, image, 2L);
    }

    private static HasMetadata version(String kind, String uid, String image, long revision) {
        OwnerReference owner = new OwnerReferenceBuilder().withKind(kind).withName("web").withUid(uid)
                .withApiVersion("apps/v1").withController(true).build();
        ObjectMeta meta = new ObjectMetaBuilder().withNamespace("team").withName("web-" + image)
                .addToOwnerReferences(owner).build();
        PodTemplateSpec tpl = template(image);
        if (DEPLOYMENT.equals(kind)) {
            meta.setAnnotations(Map.of("deployment.kubernetes.io/revision", Long.toString(revision)));
            tpl.getMetadata().getLabels().put("pod-template-hash", "hash");
            return new ReplicaSetBuilder().withMetadata(meta).withNewSpec().withTemplate(tpl).endSpec().build();
        }
        // ControllerRevision 的 data 也可能是未声明 kind 的原始模板补丁。
        return new ControllerRevisionBuilder().withMetadata(meta).withRevision(revision)
                .withData(Map.of("spec", Map.of("template", tpl))).build();
    }

    private void history(String kind, HasMetadata... versions) {
        if (DEPLOYMENT.equals(kind)) {
            List<ReplicaSet> items = Arrays.stream(versions).map(ReplicaSet.class::cast).toList();
            api.get(BASE + "replicasets", new ReplicaSetListBuilder().withItems(items).build());
            return;
        }
        List<ControllerRevision> items = Arrays.stream(versions).map(ControllerRevision.class::cast).toList();
        api.get(BASE + "controllerrevisions", new ControllerRevisionListBuilder().withItems(items).build());
    }
}
