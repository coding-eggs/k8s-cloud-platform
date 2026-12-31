package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.data.mapper.system.PlatformAppCopyMapper;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppCopy;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.models.AppCopyBindRequest;
import com.coding.platformapi.models.AppCopyStatus.Item;
import com.coding.platformapi.models.AppServiceRequest;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.util.List;
import java.util.Map;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证复制应用时目标环境需要重新绑定的资源。 */
class AppCopyBindingsTest {
    private final PlatformApplicationMapper apps = mock(PlatformApplicationMapper.class);
    private final PlatformAppCopyMapper copies = mock(PlatformAppCopyMapper.class);
    private final PlatformAppServiceMapper services = mock(PlatformAppServiceMapper.class);
    private final PlatformAppDependencyMapper dependencies = mock(PlatformAppDependencyMapper.class);
    private final PlatformMiddlewareInstanceMapper instances = mock(PlatformMiddlewareInstanceMapper.class);
    private final AppVolumeGuard guard = mock(AppVolumeGuard.class);
    private final AppCopyBindings bindings = new AppCopyBindings(copies, apps, services, dependencies, instances, guard);
    private final PlatformAppCopy copy = new PlatformAppCopy();
    private final PlatformApplication target = new PlatformApplication();
    private final PlatformAppService web = new PlatformAppService();

    private Map<String, Object> install(Map<String, Object> desired, List<PlatformAppDependency> deps) {
        AppCopyBindings.Prepared draft =
                bindings.prepare(new AppSnapshot(Map.of("web", desired), deps, Map.of("tracing", true)));
        copy.setTargetAppId("prod");
        copy.setSourceAppId("source");
        copy.setSourceReleaseNo(7);
        copy.setPendingJson(draft.pendingJson());
        when(copies.selectByTarget("prod")).thenReturn(copy);
        when(copies.selectByTargetForUpdate("prod")).thenReturn(copy);
        when(copies.updatePending(eq("prod"), anyString())).thenAnswer(inv -> {
            copy.setPendingJson(inv.getArgument(1));
            return 1;
        });
        target.setId("prod");
        target.setTenantId("tenant");
        target.setSettingsJson(AppSnapshot.JSON.writeValueAsString(draft.settings()));
        when(apps.selectById("prod")).thenReturn(target);
        when(apps.selectAccessibleById("prod", "tenant")).thenReturn(target);
        web.setServiceKey("web");
        web.setVersion(5);
        web.setDesiredJson(AppSnapshot.JSON.writeValueAsString(draft.services().get("web")));
        when(services.selectByKey("prod", "web")).thenReturn(web);
        when(services.selectByApp("prod")).thenReturn(List.of(web));
        return AppSnapshot.parseMap(web.getDesiredJson());
    }

    private List<Item> items() {
        return bindings.status("prod", "tenant").items();
    }

    private static PlatformAppDependency dep(String key, String type) {
        PlatformAppDependency d = new PlatformAppDependency();
        d.setDepKey(key);
        d.setType(type);
        return d;
    }

    @Test
    void gatewayHttpsCopyOnlyNeedsTheTargetEntryPort() {
        Map<String, Object> draft = install(Map.of("imageRepo", "registry/web", "imageTag", "v1", "port", 80,
                "expose", "gateway-https", "gatewayPathPrefix", "/api"), List.of());
        assertThat(draft).containsEntry("gatewayPathPrefix", "/api").doesNotContainKey("gatewayTlsSecret");
        assertThat(items().stream().filter(Item::required).map(Item::kind)).containsExactly("ENTRY_PORT");
    }

    @Test
    void snapshotKeepsReferenceExpressionsAndMountsWithoutExecutableSourceBindings() {
        PlatformAppDependency d = dep("db", "EXTERNAL");
        d.setExternalJson("{\"host\":\"test.internal\"}");
        Map<String, Object> desired = AppSnapshot.parseMap("""
                {"imageRepo":"registry/web","imageTag":"v1","port":80,"expose":"nodeport","nodePort":30001,
                 "env":[{"name":"HOST","kind":"REF","value":"${db.host}"},
                        {"name":"PASSWORD","kind":"SECRET","secretName":"test-password","secretKey":"password"}],
                 "volumes":[{"name":"data","type":"persistentVolumeClaim","persistentVolumeClaim":{"claimName":"test-data"}}],
                 "volumeMounts":[{"name":"data","mountPath":"/data"}],"imagePullSecrets":["test-pull"],
                 "buildSource":{"runName":"test-run"}}
                """);
        Map<String, Object> draft = install(desired, List.of(d));
        assertThat(draft.toString()).contains("${db.host}", "password", "mountPath=/data")
                .doesNotContain("test-password", "test-data", "test-pull", "30001", "test.internal", "test-run");
        assertThat(copy.getPendingJson()).contains("EXTERNAL", "db", "test-password", "test-pull", "test-data")
                .doesNotContain("test.internal");
        assertThat(desired).containsEntry("nodePort", 30001);
        assertThat(items().stream().filter(Item::required).map(Item::kind))
                .containsExactlyInAnyOrder("EXTERNAL", "ENTRY_PORT", "PVC", "SECRET", "IMAGE_PULL_SECRET");
        assertThat(bindings.status("prod","tenant").sourceReleaseNo()).isEqualTo(7);
    }

    @Test
    void originalNamesRequireAnExplicitTargetAndStaleBindingsAreRejected() {
        install(AppSnapshot.parseMap("""
                {"imageRepo":"web","imageTag":"v2","volumes":[
                   {"name":"cfg","type":"configMap","configMap":{"name":"same-name","items":[{"key":"log","path":"log"}]}},
                   {"name":"cert","type":"csi","csi":{"driver":"driver","nodePublishSecretRef":{"name":"source-cert"}}},
                   {"name":"set","type":"projected","projected":{"sources":[{"secret":{"name":"source-projected"}}]}}]}
                """), List.of());
        List<Item> pending = items().stream().filter(Item::required).toList();
        assertThat(pending).extracting(Item::logicalName).containsExactly("same-name", "source-cert", "source-projected");
        Item cfg = pending.getFirst();
        AppCopyBindRequest bind =
                new AppCopyBindRequest("prod", "tenant", "web", cfg.path(), cfg.slotId(), "same-name");
        AppServiceRequest save = bindings.bindRequest(bind, "tenant");
        assertThat(save.getDesired().toString()).contains("name=same-name", "key=log").doesNotContain("source-cert");
        assertThat(save.getVersion()).isEqualTo(5);
        web.setDesiredJson(AppSnapshot.JSON.writeValueAsString(save.getDesired()));
        assertThat(items().stream().filter(Item::required)).hasSize(2);
        assertThatThrownBy(() -> bindings.bindRequest(bind,"tenant")).hasMessageContaining("已变化");
        assertThatThrownBy(() -> bindings.bindRequest(bind,"foreign")).hasMessageContaining("应用不存在");
        Map<String, Object> current = AppSnapshot.parseMap(web.getDesiredJson());
        current.remove("volumes");
        web.setDesiredJson(AppSnapshot.JSON.writeValueAsString(current));
        assertThat(items().stream().filter(Item::required)).isEmpty();
    }

    @Test
    void multipleServicesResolveOneLogicalDependencyAndMissingSourceInstanceAllowsTargetChoice() {
        PlatformAppDependency db = dep("db", "MIDDLEWARE");
        db.setInstanceId("source-instance");
        Map<String, Object> desired = AppSnapshot.parseMap("""
                {"imageRepo":"repo","imageTag":"tag","env":[{"name":"DB","value":"${db.host}"}]}
                """);
        install(desired, List.of(db));
        PlatformAppService api = new PlatformAppService();
        api.setServiceKey("api");
        api.setDesiredJson(AppSnapshot.JSON.writeValueAsString(Map.of("configFiles",
                List.of(Map.of("path","/app.yml","content","host=${db.host}")))));
        when(services.selectByApp("prod")).thenReturn(List.of(web, api));
        List<Item> slots = items().stream().filter(Item::required).toList();
        assertThat(slots).extracting(Item::productType).containsOnlyNulls();
        assertThat(slots).extracting(Item::path).containsExactly("env[DB].value", "configFiles[/app.yml].content");
        bindings.checkDependency("prod", "db", "MIDDLEWARE", "redis");

        assertThat(bindings.reservedDependency("prod", "db")).isTrue();
        assertThat(bindings.reservedDependency("prod", "new")).isFalse();
        web.setPendingDelete(true);
        api.setPendingDelete(true);
        assertThat(bindings.reservedDependency("prod", "db")).isFalse();
        web.setPendingDelete(false);
        api.setPendingDelete(false);
        PlatformAppDependency targetDb = dep("db", "MIDDLEWARE");
        targetDb.setInstanceId("target-instance");
        when(dependencies.selectByApp("prod")).thenReturn(List.of(targetDb));
        assertThat(items().stream().filter(Item::required)).isEmpty();
        PlatformMiddlewareInstance mysql = new PlatformMiddlewareInstance();
        mysql.setCode("mysql");
        when(instances.selectByPrimaryKey("source-instance")).thenReturn(mysql);
        install(desired, List.of(db));
        assertThatThrownBy(() -> bindings.checkDependency("prod", "db", "MIDDLEWARE", "redis"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("mysql");
        bindings.forgetDependency("prod", "db");
        bindings.checkDependency("prod", "db", "MIDDLEWARE", "redis");
    }

    @Test
    void gatewayConfirmationAndHostPathApprovalSurviveReleasingThePort() {
        Map<String, Object> draft = install(AppSnapshot.parseMap("""
                {"imageRepo":"repo","imageTag":"v1","port":80,"expose":"gateway-http",
                 "volumes":[{"name":"host","type":"hostPath","hostPath":{"path":"/var/log"}}]}
                """), List.of());
        assertThat(bindings.pendingEntry("prod", "web", draft)).isTrue();
        AppSnapshot next = new AppSnapshot(Map.of("web", draft), List.of());
        bindings.releaseProblems(bindings.pendingForRelease("prod"), target, next, List.of("web"));
        verify(guard, Mockito.times(2)).assertAllowed(draft);
        bindings.savedService("prod", "web", true);
        assertThat(bindings.pendingEntry("prod","web",draft)).isFalse();
        assertThat(bindings.releaseProblems(bindings.pendingForRelease("prod"), target, next, List.of("web"))).isEmpty();
        verify(guard, Mockito.times(2)).assertAllowed(draft);
    }

    @Test
    void storageClassIsOnlyRequiredForPersistentServices() {
        Map<String, Object> draft = install(AppSnapshot.parseMap("""
                {"imageRepo":"repo","imageTag":"v1","port":8080,"persistenceEnabled":true,"storageClass":"dev-ssd"}
                """), List.of());
        assertThat(items().stream().filter(Item::required)).extracting(Item::kind).containsExactly("STORAGE_CLASS");
        draft.put("persistenceEnabled", false);
        AppCopyBindings.discardUnusedStorageSlot(draft);
        assertThat(draft).doesNotContainKey("storageClass");
        web.setDesiredJson(AppSnapshot.JSON.writeValueAsString(draft));
        assertThat(items().stream().filter(Item::required)).isEmpty();
        draft.remove("port");
        draft.put("persistenceEnabled", true);
        draft.put("storageClass", "unused-worker-class");
        assertThat(install(draft, List.of())).doesNotContainKey("storageClass");
    }

    /** 同名引用靠各自的字段路径区分，替换不能错写到前面的空槽或另一种来源。 */
    @Test
    void copyFieldsPreserveOrderingAndWriteBackToTheOriginalSlot() {
        Map<String, Object> draft = AppSnapshot.parseMap("""
                {"storageClass":"storage", "imagePullSecrets":["same", "", 4, "same"],
                 "env":[{"kind":"SECRET","name":"KEY","secretName":"same"}],
                 "volumes":[{"name":"cfg","type":"projected","projected":{"sources":[null,
                   {"secret":{"name":"same"},"configMap":{"name":"same"},"clusterTrustBundle":{"name":"same"}},
                   {"downwardAPI":{}},{"secret":{"name":"same"}}]}},
                   {"name":"disk","type":"csi","csi":{"nodePublishSecretRef":{"name":"mount"}}}]}
                """);
        List<AppCopyResources.Field> fields = AppCopyResources.fields(draft);

        assertThat(fields).extracting(AppCopyResources.Field::kind).containsExactly("STORAGE_CLASS",
                "IMAGE_PULL_SECRET", "IMAGE_PULL_SECRET", "SECRET", "SECRET", "CONFIG_MAP",
                "CLUSTER_TRUST_BUNDLE", "SECRET", "SECRET");
        assertThat(fields).extracting(AppCopyResources.Field::path).containsExactly(
                "storageClass", "imagePullSecrets[0]", "imagePullSecrets[3]", "env[KEY].secretName",
                "volumes[cfg].projected.sources[1].secret.name", "volumes[cfg].projected.sources[1].configMap.name",
                "volumes[cfg].projected.sources[1].clusterTrustBundle.name", "volumes[cfg].projected.sources[3].secret.name",
                "volumes[disk].csi.nodePublishSecretRef.name");
        for (AppCopyResources.Field field : fields) {
            field.replace().accept(field.path());
        }
        assertThat(AppCopyResources.fields(draft)).extracting(AppCopyResources.Field::value)
                .containsExactlyElementsOf(fields.stream().map(AppCopyResources.Field::path).toList());
        assertThat(draft.get("imagePullSecrets")).isEqualTo(List.of("imagePullSecrets[0]", "", 4, "imagePullSecrets[3]"));
    }
}
