package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.app.AppInitRequestDTO;
import com.coding.common.models.app.AppInitResultDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformApplicationReferenceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformApplicationReference;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppDependencyRequest;
import com.coding.platformapi.models.AppOverviewView;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;

import static org.mockito.Mockito.verifyNoInteractions;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证创建依赖时占位记录的写入顺序。 */
class AppDependencyServiceTest {

    PlatformApplicationMapper apps;
    PlatformAppServiceMapper services;
    PlatformAppDependencyMapper deps;
    PlatformAppReleaseMapper releases;
    PlatformAppExecutionMapper executions;
    PlatformMiddlewareInstanceMapper instances;
    PlatformApplicationReferenceMapper refs;
    MiddlewareService middleware;
    K8sAppClient client;
    AppDependencyService service;
    PlatformApplication app;

    @BeforeEach
    void setUp() {
        apps = mock(PlatformApplicationMapper.class);
        services = mock(PlatformAppServiceMapper.class);
        deps = mock(PlatformAppDependencyMapper.class);
        releases = mock(PlatformAppReleaseMapper.class);
        executions = mock(PlatformAppExecutionMapper.class);
        instances = mock(PlatformMiddlewareInstanceMapper.class);
        refs = mock(PlatformApplicationReferenceMapper.class);
        middleware = mock(MiddlewareService.class);
        client = mock(K8sAppClient.class);
        service = new AppDependencyService(apps, services, deps, releases, executions, instances, refs,
                middleware, client, mock(AppCopyBindings.class), Runnable::run, Mockito.mock(AppExecutionAuthorization.class));
        app = new PlatformApplication();
        app.setId("app1");
        app.setTenantId("t1");
        app.setClusterId("c1");
        app.setNamespace("demo");
        app.setSlug("shop");
        app.setLiveReleaseNo(0);
        when(apps.selectById("app1")).thenReturn(app);
        when(apps.selectAccessibleById("app1", "t1")).thenReturn(app);
        when(deps.updateById(any())).thenReturn(1);
    }

    AppDependencyRequest req(String key) {
        AppDependencyRequest r = new AppDependencyRequest();
        r.setAppId("app1");
        r.setKey(key);
        return r;
    }

    AppDependencyRequest createReq(String key) {
        AppDependencyRequest r = req(key);
        r.setType("MIDDLEWARE");
        r.setSource("CREATE");
        r.setCode("mysql");
        return r;
    }

    PlatformMiddlewareInstance instance(String id, String tenant, String ns, String appId) {
        PlatformMiddlewareInstance i = new PlatformMiddlewareInstance();
        i.setId(id);
        i.setTenantId(tenant);
        i.setClusterId("c1");
        i.setNamespace(ns);
        i.setCode("mysql");
        i.setAppId(appId);
        return i;
    }

    // ------------------------------------------------------------------ 新建

    @Test
    void createInsertsPlaceholderBeforeCreatingInstanceThenLinksIt() {
        when(middleware.defaultMode("mysql")).thenReturn("SINGLE");
        PlatformMiddlewareInstance created = instance("mwi_1", "t1", "demo", "app1");
        when(instances.selectLatestByAppNode("app1", "db")).thenReturn(created);

        service.add(createReq("db"), "alice", "t1");

        InOrder order = inOrder(deps, middleware, refs);
        order.verify(deps).insert(any(PlatformAppDependency.class));
        order.verify(middleware).create(any(), anyString(), anyString());
        order.verify(refs).insert(any(PlatformApplicationReference.class));
        ArgumentCaptor<MiddlewareCreateRequest> cap =
                ArgumentCaptor.forClass(MiddlewareCreateRequest.class);
        verify(middleware).create(cap.capture(), anyString(), anyString());
        assertThat(cap.getValue().getAppId()).isEqualTo("app1");
        assertThat(cap.getValue().getAppNodeId()).isEqualTo("db");
        assertThat(cap.getValue().getClusterId()).isEqualTo("c1");
        assertThat(cap.getValue().getNamespace()).isEqualTo("demo");
        ArgumentCaptor<PlatformAppDependency> upd = ArgumentCaptor.forClass(PlatformAppDependency.class);
        verify(deps).updateById(upd.capture());
        assertThat(upd.getValue().getInstanceId()).isEqualTo("mwi_1");
        ArgumentCaptor<PlatformApplicationReference> ref = ArgumentCaptor.forClass(PlatformApplicationReference.class);
        verify(refs).insert(ref.capture());
        assertThat(ref.getValue().getRefId()).isEqualTo("mwi_1");
        assertThat(ref.getValue().getNodeId()).isEqualTo("db");
    }

    @Test
    void duplicateKeyCreatesInstanceOnlyOnce() {
        when(middleware.defaultMode("mysql")).thenReturn("SINGLE");
        when(instances.selectLatestByAppNode("app1", "db")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));
        when(deps.insert(any())).thenReturn(1).thenThrow(new DuplicateKeyException("uk_app_dep"));

        service.add(createReq("db"), "alice", "t1");
        assertThatThrownBy(() -> service.add(createReq("db"), "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("db");

        verify(middleware, Mockito.times(1)).create(any(), anyString(), anyString());
    }

    @Test
    void failedCreateRemovesPlaceholderSoUserCanRetry() {
        when(middleware.defaultMode("mysql")).thenReturn("SINGLE");
        when(deps.insert(any())).thenAnswer(inv -> {
            ((PlatformAppDependency) inv.getArgument(0)).setId(77L);
            return 1;
        });
        when(middleware.create(any(), anyString(), anyString()))
                .thenThrow(new CloudPlatformException(EnumResponseType.ERROR, "配额不足"));

        assertThatThrownBy(() -> service.add(createReq("db"), "alice", "t1"))
                .hasMessageContaining("配额不足");

        verify(deps).deleteById(77L);
        verify(refs, never()).insert(any());
    }

    // ------------------------------------------------------------------ key 规则

    @Test
    void keyUsedByServiceIncludingPendingDeleteIsRejected() {
        PlatformAppService s = new PlatformAppService();
        s.setServiceKey("api");
        s.setPendingDelete(true);
        when(services.selectByKey("app1", "api")).thenReturn(s);

        assertThatThrownBy(() -> service.add(createReq("api"), "alice", "t1"))
                .hasMessageContaining("api");
        verify(middleware, never()).create(any(), anyString(), anyString());
    }

    @Test
    void badAndReservedKeysAreRejected() {
        for (String bad : List.of("DB", "1db", "db-env", "db-secret", "db-headless", "db-files", "a".repeat(21))) {
            assertThatThrownBy(() -> service.add(createReq(bad), "alice", "t1")).as(bad)
                    .isInstanceOf(CloudPlatformException.class);
        }
    }

    @Test
    void otherTenantIsRejected() {
        assertThatThrownBy(() -> service.add(createReq("db"), "alice", "t2"))
                .isInstanceOf(CloudPlatformException.class);
        verify(deps, never()).insert(any());
    }

    // ------------------------------------------------------------------ 绑定

    AppDependencyRequest bindReq(String key, String instanceId) {
        AppDependencyRequest r = req(key);
        r.setType("MIDDLEWARE");
        r.setSource("BIND");
        r.setInstanceId(instanceId);
        return r;
    }

    @Test
    void bindWritesBoundRowAndReference() {
        when(instances.selectAccessibleById("mwi_9", "t1")).thenReturn(instance("mwi_9", "t1", "demo", null));

        service.add(bindReq("db", "mwi_9"), "alice", "t1");

        ArgumentCaptor<PlatformAppDependency> cap = ArgumentCaptor.forClass(PlatformAppDependency.class);
        verify(deps).insert(cap.capture());
        assertThat(cap.getValue().getOwnership()).isEqualTo("BOUND");
        assertThat(cap.getValue().getInstanceId()).isEqualTo("mwi_9");
        verify(refs).insert(any(PlatformApplicationReference.class));
        verify(middleware, never()).create(any(), anyString(), anyString());
    }

    @Test
    void bindRejectsOtherTenantClusterAndDeleted() {
        PlatformMiddlewareInstance otherTenant = instance("a", "t2", "demo", null);
        PlatformMiddlewareInstance otherCluster = instance("c", "t1", "demo", null);
        otherCluster.setClusterId("c2");
        PlatformMiddlewareInstance deleted = instance("d", "t1", "demo", null);
        deleted.setDeletedAt(new Date());
        for (PlatformMiddlewareInstance i : List.of(otherTenant, otherCluster, deleted)) {
            when(instances.selectAccessibleById(i.getId(), "t1")).thenReturn(i);
            assertThatThrownBy(() -> service.add(bindReq("db", i.getId()), "alice", "t1"))
                    .as(i.getId()).isInstanceOf(CloudPlatformException.class);
        }
        verify(deps, never()).insert(any());
    }

    @Test
    void bindRefusesAnInstanceOutsideTheActiveAllocation() {
        when(instances.selectByPrimaryKey("old")).thenReturn(instance("old", "t1", "expired", null));
        assertThatThrownBy(() -> service.add(bindReq("db", "old"), "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class);
        verify(instances).selectAccessibleById("old", "t1");
        verify(deps, never()).insert(any());
    }

    @Test
    void bindCrossNamespaceIsAllowed() {
        // 实例建在租户的另一个命名空间：凭据 Secret 由平台复制过去，绑定本身不再拦
        when(instances.selectAccessibleById("mwi_9", "t1")).thenReturn(instance("mwi_9", "t1", "middleware", null));

        service.add(bindReq("db", "mwi_9"), "alice", "t1");

        ArgumentCaptor<PlatformAppDependency> cap = ArgumentCaptor.forClass(PlatformAppDependency.class);
        verify(deps).insert(cap.capture());
        assertThat(cap.getValue().getOwnership()).isEqualTo("BOUND");
        assertThat(cap.getValue().getInstanceId()).isEqualTo("mwi_9");
    }

    @Test
    void bindRejectsInstanceAlreadyUsedByThisApp() {
        PlatformAppDependency existing = new PlatformAppDependency();
        existing.setDepKey("db0");
        existing.setInstanceId("mwi_9");
        when(deps.selectByApp("app1")).thenReturn(List.of(existing));
        when(instances.selectAccessibleById("mwi_9", "t1")).thenReturn(instance("mwi_9", "t1", "demo", null));

        assertThatThrownBy(() -> service.add(bindReq("db", "mwi_9"), "alice", "t1"))
                .hasMessageContaining("db0");
    }

    // ------------------------------------------------------------------ 外部

    AppDependencyRequest externalReq(Map<String, Object> external) {
        AppDependencyRequest r = req("ext");
        r.setType("EXTERNAL");
        r.setExternal(external);
        return r;
    }

    Map<String, Object> goodExternal() {
        Map<String, Object> m = new HashMap<>();
        m.put("protocol", "mysql");
        m.put("host", "db.corp.local");
        m.put("port", 3306);
        m.put("secretName", "ext-db");
        m.put("usernameKey", "user");
        m.put("passwordKey", "pass");
        return m;
    }

    @Test
    void externalStoresAddressAndSecretReferenceOnly() {
        service.add(externalReq(goodExternal()), "alice", "t1");

        ArgumentCaptor<PlatformAppDependency> cap = ArgumentCaptor.forClass(PlatformAppDependency.class);
        verify(deps).insert(cap.capture());
        assertThat(cap.getValue().getType()).isEqualTo("EXTERNAL");
        assertThat(cap.getValue().getOwnership()).isNull();
        assertThat(cap.getValue().getExternalJson()).contains("db.corp.local").contains("ext-db");
        verify(refs, never()).insert(any());
        verify(middleware, never()).create(any(), anyString(), anyString());
    }

    @Test
    void externalRejectsPasswordAndUnknownFields() {
        for (String field : List.of("password", "passwd", "pwd", "secret", "token", "credential", "extra")) {
            Map<String, Object> m = goodExternal();
            m.put(field, "hunter2");
            assertThatThrownBy(() -> service.add(externalReq(m), "alice", "t1"))
                    .as(field).isInstanceOf(CloudPlatformException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain("hunter2"));
        }
        verify(deps, never()).insert(any());
    }

    @Test
    void externalRejectsMissingHostBadPortBadProtocolAndOrphanPasswordKey() {
        Map<String, Object> noHost = goodExternal();
        noHost.remove("host");
        Map<String, Object> badPort = goodExternal();
        badPort.put("port", 70000);
        Map<String, Object> badProto = goodExternal();
        badProto.put("protocol", "oracle");
        Map<String, Object> noSecret = goodExternal();
        noSecret.remove("secretName");
        for (Map<String, Object> m : List.of(noHost, badPort, badProto, noSecret)) {
            assertThatThrownBy(() -> service.add(externalReq(m), "alice", "t1"))
                    .isInstanceOf(CloudPlatformException.class);
        }
    }

    // ------------------------------------------------------------------ 修改外部连接

    PlatformAppDependency externalRow() {
        PlatformAppDependency d = new PlatformAppDependency();
        d.setId(7L);
        d.setAppId("app1");
        d.setDepKey("ext");
        d.setType("EXTERNAL");
        d.setExternalJson("{\"protocol\":\"mysql\",\"host\":\"old.corp.local\",\"port\":3306}");
        return d;
    }

    @Test
    void updateExternalRewritesOnlyExternalJson() {
        when(deps.selectByKey("app1", "ext")).thenReturn(externalRow());

        AppOverviewView.DependencyRow view = service.update(externalReq(goodExternal()), "t1");

        ArgumentCaptor<PlatformAppDependency> cap = ArgumentCaptor.forClass(PlatformAppDependency.class);
        verify(deps).updateById(cap.capture());
        assertThat(cap.getValue().getId()).isEqualTo(7L);
        assertThat(cap.getValue().getExternalJson()).contains("db.corp.local").contains("ext-db");
        // 选择性更新：类型、实例、初始化字段一个都不带
        assertThat(cap.getValue().getType()).isNull();
        assertThat(cap.getValue().getInstanceId()).isNull();
        assertThat(view.external()).containsEntry("host", "db.corp.local");
    }

    @Test
    void updateRejectsProtocolChangeMiddlewareMissingAndPasswordField() {
        when(deps.selectByKey("app1", "ext")).thenReturn(externalRow());
        Map<String, Object> pg = goodExternal();
        pg.put("protocol", "postgresql");
        assertThatThrownBy(() -> service.update(externalReq(pg), "t1")).hasMessageContaining("协议");

        Map<String, Object> pwd = goodExternal();
        pwd.put("password", "hunter2");
        assertThatThrownBy(() -> service.update(externalReq(pwd), "t1"))
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("hunter2"));

        PlatformAppDependency mw = externalRow();
        mw.setType("MIDDLEWARE");
        mw.setInstanceId("mwi_1");
        when(deps.selectByKey("app1", "db")).thenReturn(mw);
        AppDependencyRequest r = externalReq(goodExternal());
        r.setKey("db");
        assertThatThrownBy(() -> service.update(r, "t1")).hasMessageContaining("中间件实例页");

        AppDependencyRequest gone = externalReq(goodExternal());
        gone.setKey("nope");
        assertThatThrownBy(() -> service.update(gone, "t1")).hasMessageContaining("不存在");
        verify(deps, never()).updateById(any());
    }

    @Test
    void updateOnOtherTenantsAppIsRejected() {
        when(deps.selectByKey("app1", "ext")).thenReturn(externalRow());
        assertThatThrownBy(() -> service.update(externalReq(goodExternal()), "t2"))
                .isInstanceOf(CloudPlatformException.class);
        verify(deps, never()).updateById(any());
    }

    @Test
    void connectionsStillComeFromMiddlewareConnectionInfo() {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey("db");
        dep.setType("MIDDLEWARE");
        dep.setInstanceId("mwi_1");
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        ConnInfo info = new ConnInfo();
        info.setHost("h");
        dto.setInfo(info);
        when(middleware.connection("mwi_1", "t1")).thenReturn(dto);
        when(deps.selectByApp("app1")).thenReturn(List.of(dep));

        assertThat(service.connections("app1", "t1")).containsKey("db");
    }

    /** 实例在别的命名空间：连接信息里的 Secret 名改写成「复制到应用命名空间」的那份。 */
    MiddlewareConnectionDTO conn(String namespace, String secretName) {
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setNamespace(namespace);
        ConnInfo info = new ConnInfo();
        info.setHost("h");
        info.setSecretName(secretName);
        info.setPasswordKey("password");
        dto.setInfo(info);
        return dto;
    }

    @Test
    void connectionsRewriteCrossNamespaceSecretName() {
        PlatformAppDependency dep = depRow("cache", "BOUND", "mwi_2");
        when(deps.selectByApp("app1")).thenReturn(List.of(dep));
        when(middleware.connection("mwi_2", "t1")).thenReturn(conn("middleware", "cache-credentials"));

        ConnInfo info = service.connections("app1", "t1").get("cache");

        assertThat(info.getSecretName()).isEqualTo("mwdep-app1-cache-cache-credentials");
        assertThat(info.getSecretNamespace()).isEqualTo("middleware");
    }

    /**
     * 渲染侧的依赖来自发布快照，{@code AppSnapshot.parse} 不还原 appId——副本名必须由调用方显式给，
     * 否则和对账侧（数据库行）算出两个名字（2026-11-09 实报 CreateContainerConfigError 的根因）。
     */
    @Test
    void connectionsOfUsesThePassedAppIdNotTheSnapshotRow() {
        PlatformAppDependency fromSnapshot = depRow("cache", "BOUND", "mwi_2");
        fromSnapshot.setAppId(null);
        when(middleware.connection("mwi_2", "t1")).thenReturn(conn("middleware", "cache-credentials"));

        Map<String, ConnInfo> got = service.connectionsOf(List.of(fromSnapshot), "t1", "app1", "demo");

        assertThat(got.get("cache").getSecretName()).isEqualTo("mwdep-app1-cache-cache-credentials");
    }

    @Test
    void connectionsKeepSecretNameInSameNamespace() {
        PlatformAppDependency dep = depRow("db", "BOUND", "mwi_1");
        when(deps.selectByApp("app1")).thenReturn(List.of(dep));
        when(middleware.connection("mwi_1", "t1")).thenReturn(conn("demo", "db-credentials"));

        ConnInfo info = service.connections("app1", "t1").get("db");

        assertThat(info.getSecretName()).isEqualTo("db-credentials");
        assertThat(info.getSecretNamespace()).isNull();
    }

    @Test
    void mirrorSecretNameStaysWithinLimit() {
        assertThat(AppDependencyService.mirrorSecretName("app1", "db", "db-credentials"))
                .isEqualTo("mwdep-app1-db-db-credentials");
        // 应用 id 里的下划线不能进 Secret 名
        assertThat(AppDependencyService.mirrorSecretName("app_ab", "db", "db-credentials"))
                .isEqualTo("mwdep-app-ab-db-db-credentials");
        String longName = "x".repeat(300) + "-credentials";
        assertThat(AppDependencyService.mirrorSecretName("app1", "db", longName).length())
                .isLessThanOrEqualTo(253);
        assertThat(AppDependencyService.mirrorSecretName("app1", "db", longName))
                .isEqualTo(AppDependencyService.mirrorSecretName("app1", "db", longName));
    }

    @Test
    void incompleteLookupNeverPrunesOtherMirrorsAndRequiredDependencyFails() {
        when(deps.selectByApp("app1")).thenReturn(List.of(depRow("db", "BOUND", "mwi_1")));
        when(middleware.connection("mwi_1", "t1")).thenThrow(new IllegalStateException());
        assertThatThrownBy(() -> service.ensureMirrorSecrets(app, Set.of("db"))).hasMessageContaining("db");
        verify(client, never()).syncDependencySecrets(any());
        service.ensureMirrorSecrets(app, Set.of());
        ArgumentCaptor<AppDependencySecretRequestDTO> cap =
                ArgumentCaptor.forClass(AppDependencySecretRequestDTO.class);
        verify(client).syncDependencySecrets(cap.capture());
        assertThat(cap.getValue().isSkipPrune()).isTrue();
    }

    @Test
    void ensureMirrorSecretsCopiesOnlyCrossNamespaceCredentials() {
        PlatformAppDependency sameNs = depRow("db", "BOUND", "mwi_1");
        PlatformAppDependency crossNs = depRow("cache", "BOUND", "mwi_2");
        PlatformAppDependency noAuth = depRow("mq", "BOUND", "mwi_3");
        when(deps.selectByApp("app1")).thenReturn(List.of(sameNs, crossNs, noAuth));
        when(middleware.connection("mwi_1", "t1")).thenReturn(conn("demo", "db-credentials"));
        when(middleware.connection("mwi_2", "t1")).thenReturn(conn("middleware", "cache-credentials"));
        when(middleware.connection("mwi_3", "t1")).thenReturn(conn("middleware", null));

        service.ensureMirrorSecrets(app, Set.of("cache"));

        ArgumentCaptor<AppDependencySecretRequestDTO> cap =
                ArgumentCaptor.forClass(AppDependencySecretRequestDTO.class);
        verify(client).syncDependencySecrets(cap.capture());
        assertThat(cap.getValue().getNamespace()).isEqualTo("demo");
        assertThat(cap.getValue().getAppId()).isEqualTo("app1");
        assertThat(cap.getValue().getCopies()).hasSize(1);
        AppDependencySecretRequestDTO.Copy copy = cap.getValue().getCopies().get(0);
        assertThat(copy.getSourceNamespace()).isEqualTo("middleware");
        assertThat(copy.getSourceName()).isEqualTo("cache-credentials");
        assertThat(copy.getTargetName()).isEqualTo("mwdep-app1-cache-cache-credentials");
        assertThat(copy.isRequired()).isTrue();
    }

    @Test
    void ensureMirrorSecretsMarksUnreferencedDependenciesNotRequired() {
        when(deps.selectByApp("app1")).thenReturn(List.of(depRow("cache", "BOUND", "mwi_2")));
        when(middleware.connection("mwi_2", "t1")).thenReturn(conn("middleware", "cache-credentials"));

        service.ensureMirrorSecrets(app, Set.of());

        ArgumentCaptor<AppDependencySecretRequestDTO> cap =
                ArgumentCaptor.forClass(AppDependencySecretRequestDTO.class);
        verify(client).syncDependencySecrets(cap.capture());
        assertThat(cap.getValue().getCopies().get(0).isRequired()).isFalse();
    }

    // ------------------------------------------------------------------ 移除

    PlatformAppDependency depRow(String key, String ownership, String instanceId) {
        PlatformAppDependency d = new PlatformAppDependency();
        d.setId(5L);
        d.setAppId("app1");
        d.setDepKey(key);
        d.setType("MIDDLEWARE");
        d.setOwnership(ownership);
        d.setInstanceId(instanceId);
        return d;
    }

    PlatformAppService svcRow(String key, String envRef, boolean pendingDelete) {
        PlatformAppService s = new PlatformAppService();
        s.setServiceKey(key);
        s.setPendingDelete(pendingDelete);
        s.setDesiredJson("{\"imageRepo\":\"r\",\"imageTag\":\"1\",\"port\":80,\"replicas\":1,\"env\":["
                + "{\"name\":\"DB\",\"kind\":\"LITERAL\",\"value\":\"" + envRef + "\"}]}");
        return s;
    }

    AppDependencyRequest removeReq(String key, Boolean deleteInstance) {
        AppDependencyRequest r = req(key);
        r.setDeleteInstance(deleteInstance);
        return r;
    }

    @Test
    void removeRejectedWhileDesiredServiceReferencesItAndListsServices() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "CREATED", "mwi_1"));
        when(instances.selectByPrimaryKey("mwi_1")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));
        when(services.selectByApp("app1")).thenReturn(List.of(
                svcRow("api", "${db.host}", false), svcRow("worker", "${db.port}", false),
                svcRow("web", "plain", false)));

        assertThatThrownBy(() -> service.remove(removeReq("db", null), "alice", "t1"))
                .hasMessageContaining("api").hasMessageContaining("worker")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("web"));
        verify(deps, never()).deleteById(any());
        verify(instances, never()).clearApp(anyString());
    }

    private void liveSnapshot(int no, String json) {
        app.setLiveReleaseNo(no);
        PlatformAppRelease r = new PlatformAppRelease();
        r.setReleaseNo(no);
        r.setSnapshotJson(json);
        when(releases.selectByNo("app1", no)).thenReturn(r);
    }

    static final String SNAP_WITH_REF = "{\"services\":{\"api\":{\"imageRepo\":\"r\",\"imageTag\":\"1\",\"port\":80,"
            + "\"replicas\":1,\"env\":[{\"name\":\"DB\",\"kind\":\"LITERAL\",\"value\":\"${db.host}\"}]}},"
            + "\"dependencies\":[]}";

    @Test
    void removeRejectedWhileLiveSnapshotReferencesIt() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "BOUND", "mwi_1"));
        liveSnapshot(3, SNAP_WITH_REF);

        assertThatThrownBy(() -> service.remove(removeReq("db", null), "alice", "t1"))
                .hasMessageContaining("api");
    }

    @Test
    void removeRejectedWhileActiveExecutionSnapshotReferencesIt() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "BOUND", "mwi_1"));
        PlatformAppExecution active = new PlatformAppExecution();
        active.setReleaseNo(4);
        when(executions.selectActiveByApp("app1")).thenReturn(active);
        PlatformAppRelease r = new PlatformAppRelease();
        r.setReleaseNo(4);
        r.setSnapshotJson(SNAP_WITH_REF);
        when(releases.selectByNo("app1", 4)).thenReturn(r);

        assertThatThrownBy(() -> service.remove(removeReq("db", null), "alice", "t1"))
                .hasMessageContaining("api");
    }

    @Test
    void removeCreatedWithDeleteCallsMiddlewareDelete() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "CREATED", "mwi_1"));
        when(instances.selectByPrimaryKey("mwi_1")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));

        service.remove(removeReq("db", true), "alice", "t1");

        verify(middleware).deleteForApp("mwi_1", "app1", "alice", "t1");
        verify(instances, never()).clearApp(anyString());
        verify(refs).deleteByAppAndRef("app1", "MIDDLEWARE_INSTANCE", "mwi_1");
        verify(deps).deleteById(5L);
    }

    @Test
    void removeCreatedDefaultKeepsInstanceAndClearsItsAppSource() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "CREATED", "mwi_1"));
        when(instances.selectByPrimaryKey("mwi_1")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));

        service.remove(removeReq("db", null), "alice", "t1");

        verify(instances).clearApp("mwi_1");
        verify(middleware, never()).deleteForApp(anyString(), anyString(), anyString(), anyString());
        verify(deps).deleteById(5L);
    }

    @Test
    void failedInstanceDeleteKeepsDependencyRow() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "CREATED", "mwi_1"));
        when(instances.selectByPrimaryKey("mwi_1")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));
        when(middleware.deleteForApp(anyString(), anyString(), anyString(), anyString()))
                .thenThrow(new CloudPlatformException(EnumResponseType.ERROR, "k8s 失败"));

        assertThatThrownBy(() -> service.remove(removeReq("db", true), "alice", "t1"))
                .hasMessageContaining("k8s 失败");
        verify(deps, never()).deleteById(any());
    }

    @Test
    void removeBoundOnlyDropsTheReference() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "BOUND", "mwi_1"));

        service.remove(removeReq("db", true), "alice", "t1");

        verify(middleware, never()).deleteForApp(anyString(), anyString(), anyString(), anyString());
        verify(instances, never()).clearApp(anyString());
        verify(refs).deleteByAppAndRef("app1", "MIDDLEWARE_INSTANCE", "mwi_1");
        verify(deps).deleteById(5L);
    }

    @Test
    void deletingApplicationDetachesCreatedInstancesAndClearsReferences() {
        PlatformAppDependency created = depRow("db", "CREATED", "mwi_1");
        PlatformAppDependency bound = depRow("cache", "BOUND", "mwi_2");
        bound.setId(6L);
        when(deps.selectByApp("app1")).thenReturn(List.of(created, bound));

        service.detachForAppDelete("app1");

        // 一条语句按 app_id 转交：旧画布建的、没有依赖行的实例也在内
        verify(instances).clearByApp("app1");
        verify(instances, never()).clearApp(anyString());
        verify(deps).deleteById(5L);
        verify(deps).deleteById(6L);
        verify(refs).deleteByApp("app1");
    }

    // ------------------------------------------------------------------ 初始化

    void readyMysqlDependency(String initHash, String initStatus) {
        PlatformAppDependency d = depRow("db", "CREATED", "mwi_1");
        d.setInitHash(initHash);
        d.setInitStatus(initStatus);
        when(deps.selectByKey("app1", "db")).thenReturn(d);
        when(middleware.get("mwi_1", "t1")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));
        when(middleware.statusOf("mwi_1")).thenReturn("READY");
        ConnInfo info = new ConnInfo();
        info.setHost("mw.demo.svc");
        info.setPort(3306);
        info.setSecretName("mw-secret");
        info.setPasswordKey("password");
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(info);
        when(middleware.connection("mwi_1", "t1")).thenReturn(dto);
        when(deps.startInit(anyLong(), any())).thenReturn(1);
        when(deps.claimQueuedInit(anyLong(), anyString(), anyString())).thenReturn(1);
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.addHeader("Authorization", "Bearer tok");
        RequestContextHolder.setRequestAttributes(
                new ServletRequestAttributes(http));
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    AppDependencyRequest initReq(Boolean confirm) {
        AppDependencyRequest r = req("db");
        r.setInitPayload("create table t(id int);");
        r.setConfirm(confirm);
        return r;
    }

    @Test
    void initRejectedWhenInstanceNotReady() {
        readyMysqlDependency(null, null);
        when(middleware.statusOf("mwi_1")).thenReturn("CREATING");

        assertThatThrownBy(() -> service.init(initReq(null), "alice", "t1")).hasMessageContaining("CREATING");
        verify(client, never()).init(any());
        verify(deps, never()).startInit(anyLong(), any());
    }

    @Test
    void initSuccessRecordsHashAndRunsUnderInitiatorToken() {
        readyMysqlDependency(null, null);
        String[] seen = new String[1];
        when(client.init(any())).thenAnswer(inv -> {
            seen[0] = K8sServerGateway.delegatedAuthorization();
            AppInitResultDTO r = new AppInitResultDTO();
            r.setOk(true);
            r.setMessage("初始化完成");
            r.setLogTail("done");
            return r;
        });

        service.init(initReq(null), "alice", "t1");

        assertThat(seen[0]).isEqualTo("Bearer tok");
        ArgumentCaptor<AppInitRequestDTO> dto =
                ArgumentCaptor.forClass(AppInitRequestDTO.class);
        verify(client).init(dto.capture());
        assertThat(dto.getValue().getSecretName()).isEqualTo("mw-secret");
        assertThat(dto.getValue().getPasswordKey()).isEqualTo("password");
        assertThat(dto.getValue().getJobName()).hasSizeLessThanOrEqualTo(63);
        ArgumentCaptor<String> queued = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> running = ArgumentCaptor.forClass(String.class);
        verify(deps).startInit(ArgumentMatchers.eq(5L), queued.capture());
        verify(deps).claimQueuedInit(ArgumentMatchers.eq(5L),
                ArgumentMatchers.eq(queued.getValue()), running.capture());
        verify(deps).finishInit(ArgumentMatchers.eq(5L), ArgumentMatchers.eq(running.getValue()),
                ArgumentMatchers.eq("SUCCESS"), ArgumentMatchers.matches("[0-9a-f]{64}"),
                ArgumentMatchers.contains("done"));
    }

    @Test
    void secondRunWithoutConfirmIsRejectedButWithConfirmRuns() {
        readyMysqlDependency("a".repeat(64), "SUCCESS");

        assertThatThrownBy(() -> service.init(initReq(null), "alice", "t1")).hasMessageContaining("确认");
        verify(client, never()).init(any());

        when(client.init(any())).thenReturn(new AppInitResultDTO());
        service.init(initReq(true), "alice", "t1");
        verify(client).init(any());
    }

    @Test
    void concurrentInitIsRejectedWhenAlreadyRunning() {
        readyMysqlDependency(null, "RUNNING");
        when(deps.startInit(anyLong(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.init(initReq(null), "alice", "t1")).hasMessageContaining("正在初始化");
        verify(client, never()).init(any());
    }

    @Test
    void failedInitKeepsBusinessHintWithoutHash() {
        readyMysqlDependency(null, null);
        when(client.init(any())).thenThrow(new CloudPlatformException(EnumResponseType.ERROR, "Job 超时"));

        service.init(initReq(null), "alice", "t1");

        verify(deps).finishInit(ArgumentMatchers.eq(5L), anyString(), ArgumentMatchers.eq("FAILED"),
                ArgumentMatchers.isNull(), ArgumentMatchers.contains("Job 超时"));
    }

    /** 任务认领和失败状态不变，技术异常中的连接信息不写入初始化记录。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void initFailureDoesNotExposeConnectionDetails(CapturedOutput output) {
        readyMysqlDependency(null, null);
        when(client.init(any())).thenThrow(new IllegalStateException("private-address"));

        service.init(initReq(null), "alice", "t1");

        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(deps).finishInit(ArgumentMatchers.eq(5L), anyString(), ArgumentMatchers.eq("FAILED"),
                ArgumentMatchers.isNull(), message.capture());
        assertThat(message.getValue()).contains("初始化失败").doesNotContain("private-");
        assertThat(output.getAll()).contains("IllegalStateException").doesNotContain("private-");
    }

    /** 提交失败按原队列标识收尾，调用方仍收到原异常。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unexpectedSubmissionErrorPreservesOriginalFailure(CapturedOutput output) {
        readyMysqlDependency(null, null);
        RuntimeException failure = new IllegalStateException("private-config");
        AppDependencyService unavailable = new AppDependencyService(apps, services, deps, releases, executions,
                instances, refs, middleware, client, mock(AppCopyBindings.class), task -> {
                    throw failure;
                }, mock(AppExecutionAuthorization.class));

        assertThatThrownBy(() -> unavailable.init(initReq(null), "alice", "t1")).isSameAs(failure);
        ArgumentCaptor<String> queued = ArgumentCaptor.forClass(String.class);
        verify(deps).startInit(ArgumentMatchers.eq(5L), queued.capture());
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(deps).finishInit(ArgumentMatchers.eq(5L), ArgumentMatchers.eq(queued.getValue()),
                ArgumentMatchers.eq("FAILED"), ArgumentMatchers.isNull(), message.capture());
        assertThat(message.getValue()).contains("初始化任务提交失败").doesNotContain("private-");
        assertThat(output.getAll()).doesNotContain("private-");
        verify(client, never()).init(any());
    }

    @Test
    void initWithoutLoginTokenOrOnExternalIsRejected() {
        readyMysqlDependency(null, null);
        RequestContextHolder.resetRequestAttributes();
        assertThatThrownBy(() -> service.init(initReq(null), "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class);

        PlatformAppDependency ext = depRow("ext", null, null);
        ext.setType("EXTERNAL");
        when(deps.selectByKey("app1", "ext")).thenReturn(ext);
        AppDependencyRequest r = req("ext");
        r.setInitPayload("x");
        assertThatThrownBy(() -> service.init(r, "alice", "t1")).isInstanceOf(CloudPlatformException.class);
    }

    @Test
    void expiredQueueEntryDoesNotRunClusterJob() {
        readyMysqlDependency(null, null);
        when(deps.claimQueuedInit(anyLong(), anyString(), anyString())).thenReturn(0);
        service.init(initReq(null), "alice", "t1");
        verify(client, never()).init(any());
    }

    // ------------------------------------------------------------------ 修复轮 1

    @Test
    void createSucceedsButPlaceholderGoneHandsInstanceOverAndWritesNoReference() {
        when(middleware.defaultMode("mysql")).thenReturn("SINGLE");
        when(instances.selectLatestByAppNode("app1", "db")).thenReturn(instance("mwi_1", "t1", "demo", "app1"));
        when(deps.updateById(any())).thenReturn(0);   // 占位行已被并发移除

        assertThatThrownBy(() -> service.add(createReq("db"), "alice", "t1"))
                .hasMessageContaining("转交");

        verify(instances).clearApp("mwi_1");
        verify(refs, never()).insert(any());
    }

    @Test
    void missingLedgerRowAfterCreateDoesNotTellUserToAddAgain() {
        when(middleware.defaultMode("mysql")).thenReturn("SINGLE");
        when(instances.selectLatestByAppNode("app1", "db")).thenReturn(null);

        assertThatThrownBy(() -> service.add(createReq("db"), "alice", "t1"))
                .hasMessageContaining("不要重新添加")
                .satisfies(e -> assertThat(e.getMessage()).doesNotContain("请移除后重试"));
        verify(deps, never()).deleteById(any());
    }

    PlatformAppDependency unlinkedCreated(long ageMillis) {
        PlatformAppDependency d = depRow("db", "CREATED", null);
        d.setCreatedAt(new Date(System.currentTimeMillis() - ageMillis));
        when(deps.selectByKey("app1", "db")).thenReturn(d);
        return d;
    }

    @Test
    void removeRejectedWhileCreateIsPossiblyInFlight() {
        unlinkedCreated(10_000);

        assertThatThrownBy(() -> service.remove(removeReq("db", true), "alice", "t1"))
                .hasMessageContaining("正在创建");
        verify(deps, never()).deleteById(any());
        verify(middleware, never()).deleteForApp(anyString(), anyString(), anyString(), anyString());
    }

    @Test
    void removeResolvesAnUnlinkedCreatedInstanceByAppAndKey() {
        unlinkedCreated(10 * 60_000L);
        when(instances.selectLatestByAppNode("app1", "db")).thenReturn(instance("mwi_7", "t1", "demo", "app1"));
        when(instances.selectByPrimaryKey("mwi_7")).thenReturn(instance("mwi_7", "t1", "demo", "app1"));

        service.remove(removeReq("db", true), "alice", "t1");
        verify(middleware).deleteForApp("mwi_7", "app1", "alice", "t1");
        verify(refs).deleteByAppAndRef("app1", "MIDDLEWARE_INSTANCE", "mwi_7");
        verify(deps).deleteById(5L);

        service.remove(removeReq("db", null), "alice", "t1");
        verify(instances).clearApp("mwi_7");
    }

    @Test
    void removeUnlinkedCreatedWithNoInstanceJustDropsTheRow() {
        unlinkedCreated(10 * 60_000L);
        when(instances.selectLatestByAppNode("app1", "db")).thenReturn(null);

        service.remove(removeReq("db", true), "alice", "t1");

        verify(deps).deleteById(5L);
        verify(middleware, never()).deleteForApp(anyString(), anyString(), anyString(), anyString());
        verify(instances, never()).clearApp(anyString());
    }

    @Test
    void removeTreatsAnAlreadyDeletedInstanceAsSuccess() {
        when(deps.selectByKey("app1", "db")).thenReturn(depRow("db", "CREATED", "mwi_1"));
        PlatformMiddlewareInstance gone = instance("mwi_1", "t1", "demo", "app1");
        gone.setDeletedAt(new Date());
        when(instances.selectByPrimaryKey("mwi_1")).thenReturn(gone);

        service.remove(removeReq("db", true), "alice", "t1");

        verify(middleware, never()).deleteForApp(anyString(), anyString(), anyString(), anyString());
        verify(deps).deleteById(5L);
        verify(refs).deleteByAppAndRef("app1", "MIDDLEWARE_INSTANCE", "mwi_1");
    }

    @Test
    void removeRejectedWhileInitIsRunning() {
        PlatformAppDependency d = depRow("db", "BOUND", "mwi_1");
        d.setInitStatus("RUNNING");
        when(deps.selectByKey("app1", "db")).thenReturn(d);

        assertThatThrownBy(() -> service.remove(removeReq("db", null), "alice", "t1"))
                .hasMessageContaining("正在初始化");
        verify(deps, never()).deleteById(any());
    }

    @Test
    void externalHostMustBeAPlainHostnameOrAddress() {
        for (String bad : List.of("user:pass@db.corp", "http://db.corp", "db.corp:3306", "db corp", "db.corp/x",
                "-db", "db..corp")) {
            Map<String, Object> m = goodExternal();
            m.put("host", bad);
            assertThatThrownBy(() -> service.add(externalReq(m), "alice", "t1")).as(bad)
                    .isInstanceOf(CloudPlatformException.class)
                    .satisfies(e -> assertThat(e.getMessage()).doesNotContain(bad));
        }
        Map<String, Object> nonString = goodExternal();
        nonString.put("host", 12345);
        assertThatThrownBy(() -> service.add(externalReq(nonString), "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class);
        for (String ok : List.of("10.0.0.5", "mysql.demo.svc.cluster.local", "db")) {
            Map<String, Object> m = goodExternal();
            m.put("host", ok);
            service.add(externalReq(m), "alice", "t1");
        }
    }

    @Test
    void addedBoundDependencyReportsItsRealStatusNotCreating() {
        when(instances.selectAccessibleById("mwi_9", "t1")).thenReturn(instance("mwi_9", "t1", "demo", null));
        when(middleware.statusOf("mwi_9")).thenReturn("READY");

        assertThat(service.add(bindReq("db", "mwi_9"), "alice", "t1").status()).isEqualTo("READY");
    }

    @Test
    void dependencyRowCarriesMiddlewareCodeAndExternalHasNone() {
        PlatformMiddlewareInstance redis = instance("mwi_9", "t1", "demo", null);
        redis.setCode("redis");
        when(instances.selectAccessibleById("mwi_9", "t1")).thenReturn(redis);
        when(instances.selectByPrimaryKey("mwi_9")).thenReturn(redis);
        when(middleware.statusOf("mwi_9")).thenReturn("READY");

        assertThat(service.add(bindReq("db", "mwi_9"), "alice", "t1").code()).isEqualTo("redis");

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("protocol", "mysql");
        m.put("host", "db.example.com");
        assertThat(service.add(externalReq(m), "alice", "t1").code()).isNull();
    }

    // ---- ES 初始化

    void readyElasticsearch(String scheme) {
        readyMysqlDependency(null, null);
        PlatformMiddlewareInstance es = instance("mwi_1", "t1", "demo", "app1");
        es.setCode("elasticsearch");
        when(middleware.get("mwi_1", "t1")).thenReturn(es);
        ConnInfo info = new ConnInfo();
        info.setHost("es.demo.svc");
        info.setPort(9200);
        info.setSecretName("es-user");
        info.setPasswordKey("elastic");
        info.setExtra(scheme == null ? Map.of() : Map.of("scheme", scheme));
        MiddlewareConnectionDTO dto = new MiddlewareConnectionDTO();
        dto.setInfo(info);
        when(middleware.connection("mwi_1", "t1")).thenReturn(dto);
        when(client.init(any())).thenReturn(new AppInitResultDTO());
    }

    Map<String, String> esEnv(String scheme) {
        readyElasticsearch(scheme);
        AppDependencyRequest r = initReq(null);
        r.setInitPath("/orders");
        service.init(r, "alice", "t1");
        ArgumentCaptor<AppInitRequestDTO> dto =
                ArgumentCaptor.forClass(AppInitRequestDTO.class);
        verify(client).init(dto.capture());
        return dto.getValue().getEnv();
    }

    @Test
    void elasticsearchInitUsesTheInstancesSchemeAndTheRequestedPath() {
        assertThat(esEnv("https")).containsEntry("URL", "https://es.demo.svc:9200")
                .containsEntry("INDEX_PATH", "/orders").doesNotContainKey("PATH");
    }

    @Test
    void elasticsearchInitUsesHttpWhenTlsIsOff() {
        assertThat(esEnv("http")).containsEntry("URL", "http://es.demo.svc:9200");
    }

    @Test
    void elasticsearchInitRequiresAValidPath() {
        readyElasticsearch("https");
        for (String bad : new String[]{null, "", "orders", "/a b", "/x';rm"}) {
            AppDependencyRequest r = initReq(null);
            r.setInitPath(bad);
            assertThatThrownBy(() -> service.init(r, "alice", "t1")).as(String.valueOf(bad))
                    .isInstanceOf(CloudPlatformException.class);
        }
        verify(client, never()).init(any());
    }

    @Test
    void nonElasticsearchEnvHasNoUrlOrIndexPath() {
        readyMysqlDependency(null, null);
        when(client.init(any())).thenReturn(new AppInitResultDTO());
        service.init(initReq(null), "alice", "t1");
        ArgumentCaptor<AppInitRequestDTO> dto =
                ArgumentCaptor.forClass(AppInitRequestDTO.class);
        verify(client).init(dto.capture());
        assertThat(dto.getValue().getEnv()).containsOnlyKeys("HOST", "PORT");
    }

    // ---- 并发上限与关闭

    @Test
    void rejectedSubmissionMarksFailedAndTellsUserToRetryLater() {
        readyMysqlDependency(null, null);
        AppDependencyService busy = new AppDependencyService(apps, services, deps, releases, executions, instances,
                refs, middleware, client, mock(AppCopyBindings.class), r -> {
                    throw new RejectedExecutionException("full");
                }, Mockito.mock(AppExecutionAuthorization.class));

        assertThatThrownBy(() -> busy.init(initReq(null), "alice", "t1")).hasMessageContaining("过多");
        ArgumentCaptor<String> queued = ArgumentCaptor.forClass(String.class);
        verify(deps).startInit(ArgumentMatchers.eq(5L), queued.capture());
        verify(deps).finishInit(ArgumentMatchers.eq(5L), ArgumentMatchers.eq(queued.getValue()),
                ArgumentMatchers.eq("FAILED"), ArgumentMatchers.isNull(), anyString());
    }

    @Test
    void ownedPoolIsShutDownOnClose() {
        ExecutorService pool = mock(ExecutorService.class);
        new AppDependencyService(apps, services, deps, releases, executions, instances, refs, middleware, client, mock(AppCopyBindings.class),
                pool, Mockito.mock(AppExecutionAuthorization.class)).shutdown();
        verify(pool).shutdownNow();
    }
}
