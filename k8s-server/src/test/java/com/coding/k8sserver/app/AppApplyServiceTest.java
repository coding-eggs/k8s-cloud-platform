package com.coding.k8sserver.app;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppApplyRequestDTO;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppPruneRequestDTO;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.TenantSchedulingGuard;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.kube.ManifestApplier;
import com.coding.k8sserver.services.BusinessCredentials;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 验证应用清单提交及 Helm 失败的传播。 */
class AppApplyServiceTest {

    private static ManifestApplier helm(boolean ok) {
        return new ManifestApplier() {
            @Override
            public HelmResult applyServerSide(KubernetesClient client, String manifest,
                                                                        String defaultNamespace) {
                return new HelmResult(ok, ok ? 0 : 1, ok ? "applied" : "boom");
            }

            @Override
            public HelmResult deleteManifest(KubernetesClient client, String manifest,
                                                                       String defaultNamespace) {
                return new HelmResult(true, 0, "");
            }
        };
    }

    private static AppObjectRefDTO ref(String kind, String name) {
        AppObjectRefDTO r = new AppObjectRefDTO();
        r.setApiVersion("v1");
        r.setKind(kind);
        r.setNamespace("demo");
        r.setName(name);
        return r;
    }

    @Test
    void applyFailsLoudlyOnHelmError() {
        AppApplyService svc = new AppApplyService(helm(false), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        AppApplyRequestDTO req = new AppApplyRequestDTO();
        req.setClusterId("c1");
        req.setContext(new AppExecutionContext("a", "t", "c1", "demo", "id", "uid"));
        req.setManifest("apiVersion: v1\nkind: ConfigMap\n");

        assertThatThrownBy(() -> svc.apply(req))
                .hasMessageContaining("清单写入失败").hasMessageNotContaining("boom");
    }

    @Test
    void gpuDenialOnReplayPreservesReasonAndValidationErrorCode() {
        AppGpuRelease gpu = Mockito.mock(AppGpuRelease.class);
        AppApplyRequestDTO request = new AppApplyRequestDTO();
        request.setClusterId("c1");
        request.setContext(new AppExecutionContext("app", "t", "c1", "ns", "id", "uid"));
        request.setManifest("metadata: {labels: {platform.io/gpu-spec: rtx}}");
        String reason = "主容器 GPU 规格 rtx 配额不足";
        Mockito.doThrow(new BusinessValidationException(reason)).when(gpu).check("c1", "t", request.getManifest(), null);
        assertThatThrownBy(() -> new AppApplyService(helm(true), mock(AppTargetGuard.class), gpu, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS)).apply(request))
                .isInstanceOfSatisfying(CloudPlatformException.class, e -> {
                    assertThat(e.getCode()).isEqualTo(EnumResponseType.METHOD_ARGUMENT_NOT_VALID_EXCEPTION.getCode());
                    assertThat(e.getMessage()).isEqualTo(reason);
                });
    }

    @Test
    void pruneSkipsPvcUnlessExplicitlyAllowed() {
        AppPruneRequestDTO req = new AppPruneRequestDTO();
        req.setClusterId("c1");
        req.setContext(new AppExecutionContext("a", "t", "c1", "demo", "id", "uid"));
        req.setDeletePvc(false);
        req.setObjects(List.of(ref("PersistentVolumeClaim", "demo-web-data"), ref("Service", "demo-old")));

        RecordingAppApplyService svc = new RecordingAppApplyService();
        int deleted = svc.prune(req);

        assertThat(deleted).isEqualTo(1);
        assertThat(svc.deleted).containsExactly("Service/demo-old");
    }

    @Test
    void pruneDeletesPvcWhenExplicitlyAllowed() {
        AppPruneRequestDTO req = new AppPruneRequestDTO();
        req.setClusterId("c1");
        req.setContext(new AppExecutionContext("a", "t", "c1", "demo", "id", "uid"));
        req.setDeletePvc(true);
        req.setObjects(List.of(ref("PersistentVolumeClaim", "demo-web-data")));

        RecordingAppApplyService svc = new RecordingAppApplyService();

        assertThat(svc.prune(req)).isEqualTo(1);
        assertThat(svc.deleted).containsExactly("PersistentVolumeClaim/demo-web-data");
    }

    /** 把「真正删对象」换成一个可断言的记录器。 */
    static class RecordingAppApplyService extends AppApplyService {

        final List<String> deleted = new ArrayList<>();

        RecordingAppApplyService() {
            super(null, mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        }

        @Override
        void deleteObject(KubernetesClient client, AppExecutionContext context, AppObjectRefDTO ref) {
            deleted.add(ref.getKind() + "/" + ref.getName());
        }
    }

    /** 记录调用顺序的假 applier：live 副本按 kind/name 给 */
    private static ManifestApplier recording(List<String> calls, Map<String, Integer> live) {
        return new ManifestApplier() {
            @Override
            public HelmResult applyServerSide(KubernetesClient client, String manifest,
                                                                        String defaultNamespace) {
                calls.add("apply:" + manifest.length());
                return new HelmResult(true, 0, "applied");
            }

            @Override
            public HelmResult applyServerSide(KubernetesClient client, String manifest,
                                                                        String defaultNamespace, String fieldManager) {
                calls.add("handover:" + fieldManager + ":" + manifest.replace("\n", " ").trim());
                return new HelmResult(true, 0, "applied");
            }

            @Override
            public Integer liveReplicas(KubernetesClient client, String apiVersion, String kind, String namespace, String name) {
                return live.get(kind + "/" + name);
            }
        };
    }

    private static final String HPA_MANIFEST = """
            apiVersion: apps/v1
            kind: StatefulSet
            metadata:
              name: shop-db
              namespace: demo
            spec:
              template: {spec: {automountServiceAccountToken: false}}
              serviceName: shop-db-headless
            ---
            apiVersion: apps/v1
            kind: Deployment
            metadata:
              name: shop-api
              namespace: demo
            spec:
              template: {spec: {automountServiceAccountToken: false}}
              replicas: 2
            ---
            apiVersion: apps/v1
            kind: Deployment
            metadata:
              name: shop-new
              namespace: demo
            spec: {template: {spec: {automountServiceAccountToken: false}}}
            """;

    @Test
    void workloadWithoutReplicasIsHandedOverAtLiveCountBeforeApply() {
        List<String> calls = new ArrayList<>();
        AppApplyService svc = new AppApplyService(recording(calls, Map.of("StatefulSet/shop-db", 3)), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        AppApplyRequestDTO req = new AppApplyRequestDTO();
        req.setClusterId("c1");
        req.setContext(new AppExecutionContext("a", "t", "c1", "demo", "id", "uid"));
        req.setManifest(HPA_MANIFEST);

        svc.apply(req);

        // shop-db：清单不写 replicas、线上有 3 → 先由交接 manager 认领 3；shop-api 写了 replicas、shop-new 线上不存在 → 不交接
        assertThat(calls).hasSize(2);
        assertThat(calls.get(0)).startsWith("handover:" + AppApplyService.REPLICAS_HANDOVER_MANAGER + ":")
                .contains("kind: StatefulSet").contains("name: shop-db").contains("namespace: demo").contains("replicas: 3");
        assertThat(calls.get(1)).startsWith("apply:");
    }

    @Test
    void manifestWithReplicasSkipsHandover() {
        List<String> calls = new ArrayList<>();
        AppApplyService svc = new AppApplyService(recording(calls, Map.of("Deployment/shop-api", 5)), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        AppApplyRequestDTO req = new AppApplyRequestDTO();
        req.setClusterId("c1");
        req.setContext(new AppExecutionContext("a", "t", "c1", "demo", "id", "uid"));
        req.setManifest("apiVersion: apps/v1\nkind: Deployment\nmetadata:\n  name: shop-api\n  namespace: demo\nspec:\n  template: {spec: {automountServiceAccountToken: false}}\n  replicas: 2\n");

        svc.apply(req);

        assertThat(calls).singleElement().asString().startsWith("apply:");
    }

    // ---------- 按 kind 过滤（ROUTE 阶段，2026-11-09） ----------

    private static final String MIXED = """
            apiVersion: v1
            kind: Service
            metadata:
              name: shop-api
              namespace: demo
            ---
            apiVersion: gateway.networking.k8s.io/v1
            kind: HTTPRoute
            metadata:
              name: shop-api
              namespace: demo
            spec:
              rules:
                - backendRefs:
                    - name: shop-api
                      port: 80
            """;

    private static ManifestApplier recording(List<String> sent) {
        return new ManifestApplier() {
            @Override
            public HelmResult applyServerSide(KubernetesClient client, String manifest,
                                                                        String defaultNamespace) {
                sent.add(manifest);
                return new HelmResult(true, 0, "applied");
            }
        };
    }

    private static AppApplyRequestDTO mixed() {
        AppApplyRequestDTO req = new AppApplyRequestDTO();
        req.setClusterId("c1");
        req.setContext(new AppExecutionContext("a", "t", "c1", "demo", "id", "uid"));
        req.setManifest(MIXED);
        return req;
    }

    @Test
    void retainedDeploymentIsNeitherRevalidatedAsNewNorWritten() {
        AppApplyRequestDTO req = mixed();
        req.setRetainedNodes(Set.of("server"));
        req.setManifest("""
                apiVersion: apps/v1
                kind: Deployment
                metadata: {name: demo-server, namespace: demo, labels: {platform.coding/app-node: server}}
                spec: {template: {spec: {volumes: [{name: data, hostPath: {path: /movie}}]}}}
                ---
                apiVersion: v1
                kind: ConfigMap
                metadata: {name: demo-web-env, namespace: demo, labels: {platform.coding/app-node: web}}
                """);
        ArrayList<String> sent = new ArrayList<String>();
        AppTargetGuard guard = mock(AppTargetGuard.class);
        AppObjectRefDTO existing = ref("Deployment", "demo-server");
        existing.setObjectUid("uid-1");
        Mockito.when(guard.retainedRefs(Mockito.any(), Mockito.eq(req.getContext()),
                Mockito.contains("demo-server"))).thenReturn(List.of(existing));
        AppApplyService service = new AppApplyService(recording(sent), guard, null, mock(TenantSchedulingGuard.class),
                mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        assertThat(service.apply(req)).containsExactly(existing);
        assertThat(sent).singleElement().asString().contains("demo-web-env").doesNotContain("demo-server", "hostPath");
        req.setRetainedNodes(Set.of());
        assertThatThrownBy(() -> service.apply(req)).hasMessageContaining("hostPath");
    }

    @Test
    void skipKindsDropsRoutesFromTheManifest() {
        List<String> sent = new ArrayList<>();
        AppApplyRequestDTO req = mixed();
        req.setSkipKinds(Set.of("HTTPRoute", "TCPRoute"));
        new AppApplyService(recording(sent), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS)).apply(req);

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).contains("kind: Service").doesNotContain("HTTPRoute");
    }

    @Test
    void onlyKindsKeepsOnlyRoutes() {
        List<String> sent = new ArrayList<>();
        AppApplyRequestDTO req = mixed();
        req.setOnlyKinds(Set.of("HTTPRoute", "TCPRoute"));
        new AppApplyService(recording(sent), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS)).apply(req);

        assertThat(sent).hasSize(1);
        assertThat(sent.get(0)).contains("kind: HTTPRoute").contains("backendRefs").doesNotContain("kind: Service");
        assertThat(ManifestApplier.parse(sent.get(0))).hasSize(1);
    }

    @Test
    void emptyAfterFilterIsANoop() {
        List<String> sent = new ArrayList<>();
        AppApplyRequestDTO req = mixed();
        req.setOnlyKinds(Set.of("TCPRoute"));
        new AppApplyService(recording(sent), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS)).apply(req);

        assertThat(sent).isEmpty();
    }

    @Test
    void noFilterSendsTheManifestVerbatim() {
        List<String> sent = new ArrayList<>();
        new AppApplyService(recording(sent), mock(AppTargetGuard.class), null, mock(TenantSchedulingGuard.class), Mockito.mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS)).apply(mixed());

        assertThat(sent).containsExactly(MIXED);
    }

    /** 回放 GPU 清单时的参数解析故障使用固定提示，不能改变校验业务码。 */
    @Test
    void replayNeverEchoesGpuParserInput() {
        AppGpuRelease gpu = mock(AppGpuRelease.class);
        AppApplyRequestDTO request = new AppApplyRequestDTO();
        request.setClusterId("c1");
        request.setContext(new AppExecutionContext("app", "t", "c1", "ns", "id", "uid"));
        request.setManifest("metadata: {labels: {platform.io/gpu-spec: rtx}}");
        Mockito.doThrow(new IllegalArgumentException("private-manifest"))
                .when(gpu).check("c1", "t", request.getManifest(), null);
        AppApplyService service = new AppApplyService(helm(true), mock(AppTargetGuard.class), gpu,
                mock(TenantSchedulingGuard.class), mock(BusinessCredentials.class, Mockito.RETURNS_DEEP_STUBS));
        assertThatThrownBy(() -> service.apply(request)).isInstanceOfSatisfying(CloudPlatformException.class, e -> {
            assertThat(e.getCode()).isEqualTo(1005);
            assertThat(e.getMsg()).contains("GPU").doesNotContain("private-");
        });
    }
}
