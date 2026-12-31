package com.coding.platformapi.services;

import com.coding.common.audit.AuditRecorder;
import com.coding.common.components.jwt.AuthorizationView;
import com.coding.common.components.jwt.PermissionClosureService;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.system.PlatformAppExecutionMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.k8s.K8sServerGateway;
import com.coding.platformapi.models.AppReleaseRequest.BuildArtifact;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 验证同次流水线运行产生多个镜像时的应用部署行为。 */
class PipelineAutoDeployServiceTest {
    private final PlatformPipelineRunMapper runs = mock();
    private final PlatformApplicationMapper apps = mock();
    private final PlatformAppExecutionMapper executions = mock();
    private final AppReleaseService releases = mock();
    private final CredentialService credentials = mock();
    private final PermissionClosureService permissions = mock();
    private final AuthContext auth = new AuthContext(JsonMapper.builder().build(), "data");
    private final JwtDecoder decoder = mock();
    private final StringRedisTemplate redis = mock();
    private final ValueOperations<String, String> values = mock();
    private final AuditRecorder audit = mock(AuditRecorder.class);
    private final PipelineAutoDeployService service = new PipelineAutoDeployService(
            runs, apps, executions, releases, credentials, permissions, auth, decoder, redis, audit);
    private final PipelineAutoDeployService.Target target = new PipelineAutoDeployService.Target("push", "app", "api");
    private final PlatformPipelineRun run = new PlatformPipelineRun();
    private final PlatformApplication app = new PlatformApplication();
    private static final String KEY = "platform:pipeline:deploy:cred:build";

    @BeforeEach
    void setup() {
        run.setId("r");
        run.setRunName("build");
        run.setTenantId("tenant");
        run.setTriggeredBy("alice");
        run.setNamespace("ns");
        run.setClusterId("c");
        run.setStatus("RUNNING");
        run.setCanvasJson("""
                {"nodes":[{"type":"image","id":"push","config":{"registryConnectionId":"harbor","imageName":"api"}}]}
                """);
        run.setParametersJson("""
                {"autoDeploy":{"nodeId":"push","appId":"app","serviceKey":"api"}}
                """);
        app.setId("app");
        app.setAllocationId("original");
        app.setNamespaceUid("uid");
        app.setTenantId("tenant");
        app.setClusterId("c");
        app.setNamespace("ns");
        when(runs.selectById("r")).thenReturn(run);
        when(apps.selectById("app")).thenReturn(app);
        when(apps.selectAccessibleById("app", "tenant")).thenReturn(app);
        when(credentials.endpointOnlyRef("harbor", null, "tenant"))
                .thenReturn(new PipelineConnectionRef("harbor", "https://registry:8443/", null, null, "proj"));
        when(releases.checkAutomaticTargets(app, Map.of("api", "registry:8443/proj/api"))).thenReturn(3);
        Jwt jwt = new Jwt("opaque", Instant.now(), Instant.now().plusSeconds(300), Map.of("alg","none"),
                Map.of("data", Map.of("username", "alice","tenantInfo", Map.of("tenantId", "tenant"))));
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(jwt));
        when(decoder.decode("opaque")).thenReturn(jwt);
        when(permissions.permissions("alice", "tenant")).thenReturn(List.of("tenant:application:write"));
        when(permissions.view("alice", "tenant")).thenReturn(new AuthorizationView(
                List.of(), List.of("tenant:application:write")));
        when(redis.opsForValue()).thenReturn(values);
        doAnswer(call -> {
            Duration ttl = call.getArgument(2);
            assertThat(ttl).isPositive().isLessThanOrEqualTo(Duration.ofSeconds(300));
            String value = call.getArgument(1);
            when(values.get(KEY)).thenReturn(value);
            return null;
        }).when(values).set(eq(KEY), anyString(), any(Duration.class));
    }

    @AfterEach
    void cleanup() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void fiveImagesFromOnePipelineAreBoundToOneApplicationRelease() {
        JsonMapper json = JsonMapper.builder().build();
        List<String> keys = List.of("platform-api", "platform-auth", "platform-gateway", "platform-web", "k8s-server");
        List<Map<String, Object>> images = keys.stream().map(key -> Map.of("type", "image", "id", "push-" + key,
                "config", Map.of("registryConnectionId", "harbor", "imageName", key))).toList();
        List<Map<String, String>> bindings =
                keys.stream().map(key -> Map.of("nodeId", "push-" + key, "serviceKey", key)).toList();
        PipelineRunParameters params = json.convertValue(Map.of("autoDeploy", Map.of("appId", "app", "targets", bindings, "note", "验证服务探针")),
                PipelineRunParameters.class);
        run.setCanvasJson(params.apply(json.writeValueAsString(Map.of("nodes", images)), Set.of(), false));
        run.setParametersJson(json.writeValueAsString(params));
        assertThat(PipelineRunParameters.forRetry(run.getParametersJson())).isNull();
        Map<String, String> repositories = new LinkedHashMap<>();
        keys.forEach(key -> repositories.put(key, "registry:8443/proj/" + key));
        when(releases.checkAutomaticTargets(app, repositories)).thenReturn(3);

        service.prepare(run, params.autoDeploy());
        verify(credentials).endpointOnlyRef("harbor", null, "tenant");
        verify(releases).checkAutomaticTargets(app, repositories);
        assertThat(run.getDeployStatus()).isEqualTo("WAITING");
        SecurityContextHolder.clearContext();
        run.setStatus("SUCCEEDED");
        service.advance(run);
        List<BuildArtifact> expected =
                keys.stream().map(key -> new BuildArtifact("build", "push-" + key, key)).toList();
        verify(releases).createAutomatic(eq("app"), eq("alice"), eq("tenant"), eq(expected),
                argThat(release -> release.liveReleaseNo() == 3 && "验证服务探针".equals(release.note())));
        verifyNoMoreInteractions(releases);
        verify(redis).delete(KEY);
    }

    @Test
    void aSingleImageMayBackMultipleServicesButNotTheSameServiceTwice() {
        JsonMapper json = JsonMapper.builder().build();
        PipelineRunParameters params = json.readValue("""
                {"autoDeploy":{"appId":"app","targets":[
                  {"nodeId":"push","serviceKey":"api"},{"nodeId":"push","serviceKey":"worker"}]}}
                """, PipelineRunParameters.class);
        service.prepare(run, params.autoDeploy());
        verify(releases).checkAutomaticTargets(app, Map.of("api", "registry:8443/proj/api",
                "worker", "registry:8443/proj/api"));
        verify(credentials).endpointOnlyRef("harbor", null, "tenant");
    }

    @Test
    void malformedAmbiguousOrMaskedTargetsCannotStartPartialReleases() {
        JsonMapper json = JsonMapper.builder().build();
        PipelineAutoDeployService.Binding item = new PipelineAutoDeployService.Binding("push", "api");
        for (PipelineAutoDeployService.Target invalid : List.of(
                new PipelineAutoDeployService.Target("app", List.of(), null, null, null),
                new PipelineAutoDeployService.Target("app", List.of(item), "push", "api", null),
                new PipelineAutoDeployService.Target("app", List.of(item, item), null, null, null),
                new PipelineAutoDeployService.Target("app", List.of(item), null, null, "a".repeat(513)),
                new PipelineAutoDeployService.Target("app", List.of(item,
                        new PipelineAutoDeployService.Binding("second", "")), null, null, null))) {
            assertThatThrownBy(() -> service.prepare(run, invalid)).isInstanceOf(CloudPlatformException.class);
        }
        PipelineRunParameters params = json.readValue("""
                {"autoDeploy":{"appId":"app","targets":[
                  {"nodeId":"push","serviceKey":"api"},{"nodeId":"second","serviceKey":"worker"}]}}
                """, PipelineRunParameters.class);
        String canvas = """
                {"nodes":[{"id":"push","type":"image"},{"id":"second","type":"image"}]}
                """;
        assertThatThrownBy(() -> params.apply(canvas, Set.of("second"), false))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("second");
        assertThatThrownBy(() -> params.apply(run.getCanvasJson(), Set.of(), false))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("second");
        verifyNoInteractions(values, releases);
    }

    @Test
    void unauthorizedOrCrossNamespaceIsRejectedBeforeDelegation() {
        app.setNamespace("other");
        assertThatThrownBy(() -> service.prepare(run, target)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("命名空间");
        app.setNamespace("ns");
        when(permissions.permissions("alice", "tenant")).thenReturn(List.of("tenant:pipeline:run"));
        assertThatThrownBy(() -> service.prepare(run, target)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("发布权限");
        verifyNoInteractions(values);
    }

    @Test
    void unsuccessfulBuildSkipsDeploymentAndDiscardsTemporaryCredential() {
        service.prepare(run, target);
        assertThat(run.getDeployStatus()).isEqualTo("WAITING");
        service.advance(run);
        verifyNoInteractions(decoder);
        run.setStatus("FAILED");
        service.advance(run);
        verify(runs).updateDeployment(eq("r"), eq("WAITING"), eq("SKIPPED"), anyString(), isNull());
        verify(redis).delete(KEY);
        verifyNoInteractions(decoder);
    }

    @Test
    void permissionRevokedWhileBuildingCannotLaunchARelease() {
        service.prepare(run, target);
        when(permissions.permissions("alice", "tenant")).thenReturn(List.of());
        SecurityContextHolder.clearContext();
        run.setStatus("SUCCEEDED");
        service.advance(run);
        verify(runs).updateDeployment(eq("r"), eq("WAITING"), eq("SKIPPED"), contains("发布权限"), isNull());
        verify(redis).delete(KEY);
        verify(releases, never()).createAutomatic(any(), any(), any(), any(), any());
        assertThat(auth.current()).isNull();
    }

    @Test
    void namespaceRecreationDuringBuildSkipsRelease() {
        service.prepare(run, target);
        app.setNamespaceUid("replacement");
        run.setStatus("SUCCEEDED");
        service.advance(run);
        verify(runs).updateDeployment(eq("r"), eq("WAITING"), eq("SKIPPED"), contains("分配已变更"), isNull());
        verify(releases, never()).createAutomatic(any(), any(), any(), any(), any());
        verify(redis).delete(KEY);
    }

    @Test
    void expiredDelegationFailsClosedAndLeavesTheSuccessfulBuildIntact() {
        service.prepare(run, target);
        when(values.get(KEY)).thenReturn(null);
        run.setStatus("SUCCEEDED");
        service.advance(run);
        verify(runs).updateDeployment(eq("r"), eq("WAITING"), eq("FAILED"), contains("失效"), isNull());
        verify(releases, never()).createAutomatic(any(), any(), any(), any(), any());
        assertThat(run.getStatus()).isEqualTo("SUCCEEDED");
    }

    @Test
    void manuallyResumedExecutionRejoinsTrackingWithoutLaunchingAnotherRelease() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        JdbcTemplate db = new JdbcTemplate(ds);
        db.execute("""
                create table platform_pipeline_run (namespace_retired boolean default false,id varchar primary key, run_name varchar, status varchar,
                  deploy_status varchar, deploy_execution_id bigint, deploy_message varchar, created_at timestamp)
                """);
        db.execute("""
                create table platform_app_execution (id bigint primary key, app_id varchar, release_no int,
                  status varchar, stage varchar, message varchar, lease_until timestamp, owner_id varchar,
                  started_by varchar, started_at timestamp, finished_at timestamp)
                """);
        db.update("""
                insert into platform_pipeline_run (id,run_name,status,deploy_status,deploy_execution_id)
                values ('r','build','SUCCEEDED','DEPLOYING',42), ('no-id','other','SUCCEEDED','FAILED',null)
                """);
        db.update("insert into platform_app_execution (id,release_no,status) values (42,7,'INTERRUPTED')");
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformPipelineRunMapper.xml"),
                new ClassPathResource("mapper/system/PlatformAppExecutionMapper.xml"));
        SqlSessionTemplate sql = new SqlSessionTemplate(factory.getObject());
        PlatformPipelineRunMapper records = sql.getMapper(PlatformPipelineRunMapper.class);
        PipelineAutoDeployService worker = new PipelineAutoDeployService(records, apps, sql.getMapper(PlatformAppExecutionMapper.class),
                releases, credentials, permissions, auth, decoder, redis, audit);
        String status = "select deploy_status from platform_pipeline_run where id = 'r'";
        records.listPendingDeployments().forEach(worker::advance);
        assertThat(db.queryForObject(status, String.class)).isEqualTo("FAILED");
        assertThat(records.listPendingDeployments()).isEmpty();
        db.update("update platform_app_execution set status='PENDING' where id=42");
        records.listPendingDeployments().forEach(worker::advance);
        assertThat(db.queryForObject(status, String.class)).isEqualTo("DEPLOYING");
        db.update("update platform_app_execution set status='FAILED' where id=42");
        records.listPendingDeployments().forEach(worker::advance);
        assertThat(db.queryForObject(status, String.class)).isEqualTo("FAILED");
        assertThat(records.listPendingDeployments()).isEmpty();
        // 再次续跑后，在下一次扫描前已经结束。
        db.update("update platform_app_execution set status='SUCCESS' where id=42");
        records.listPendingDeployments().forEach(worker::advance);
        assertThat(db.queryForObject(status, String.class)).isEqualTo("SUCCEEDED");
        assertThat(records.listPendingDeployments()).isEmpty();
        verify(releases, never()).createAutomatic(any(), any(), any(), any(), any());
    }

    @Test
    void releaseBindsOnlyOnceThenFollowsTheCreatedExecution() {
        service.prepare(run, target);
        assertThat(run.getParametersJson()).doesNotContain("opaque");
        SecurityContextHolder.clearContext();
        run.setStatus("SUCCEEDED");
        when(runs.updateDeployment(eq("r"), eq("WAITING"), eq("DEPLOYING"), anyString(), eq(42L))).thenReturn(1);
        when(releases.createAutomatic(eq("app"), eq("alice"), eq("tenant"),
                eq(List.of(new BuildArtifact("build","push","api"))), any())).thenAnswer(call -> {
            assertThat(auth.current().getUsername()).isEqualTo("alice");
            assertThat(K8sServerGateway.delegatedAuthorization()).isEqualTo("Bearer opaque");
            AppReleaseService.AutomaticRelease request = call.getArgument(4);
            assertThat(request.liveReleaseNo()).isEqualTo(3);
            request.bindExecution().accept(42L);
            return 42L;
        });
        service.advance(run);
        assertThat(auth.current()).isNull();
        assertThat(K8sServerGateway.delegatedAuthorization()).isNull();
        verify(audit).record(ArgumentMatchers.argThat(row ->
                "42".equals(row.getExecutionId()) && "alice".equals(row.getActorUsername())
                && "TENANT_MEMBER".equals(row.getAccessMode()) && "TENANT".equals(row.getViewType())
                && "tenant".equals(row.getTenantId()) && "ns".equals(row.getNamespace())
                && "c".equals(row.getClusterId()) && "application:auto-submit".equals(row.getAction())
                && row.getHttpMethod() == null && "NONE".equals(row.getExecutionIdentity())));
        verify(runs).updateDeployment(eq("r"), eq("WAITING"), eq("DEPLOYING"), anyString(), eq(42L));
        verify(redis).delete(KEY);
        PlatformPipelineRun stale = new PlatformPipelineRun();
        stale.setId("r");
        stale.setStatus("SUCCEEDED");
        stale.setDeployStatus("WAITING");
        run.setDeployStatus("DEPLOYING");
        run.setDeployExecutionId(42L);
        service.advance(stale);
        PlatformAppExecution execution = new PlatformAppExecution();
        execution.setStatus("SUCCESS");
        execution.setReleaseNo(4);
        when(executions.selectById(42L)).thenReturn(execution);
        service.advance(run);
        verify(runs).updateDeployment(eq("r"), eq("DEPLOYING"), eq("SUCCEEDED"), contains("4"), eq(42L));
        verify(releases).createAutomatic(any(), any(), any(), any(), any());
    }

    /** 查询失败仍释放扫描标记。下一轮中单条记录失败也不能阻止后续运行推进。 */
    @Test
    void failedScanResetsGuardAndNextBatchIsolatesRunFailures() throws Exception {
        CompletableFuture<Thread> first = new CompletableFuture<>();
        CompletableFuture<Thread> next = new CompletableFuture<>();
        PlatformPipelineRun broken = new PlatformPipelineRun();
        broken.setRunName("broken");
        broken.setId("bad");
        broken.setDeployStatus("WAITING");
        broken.setStatus("SUCCEEDED");
        run.setDeployStatus("WAITING");
        run.setStatus("FAILED");
        when(runs.selectById("bad")).thenThrow(new IllegalStateException("unavailable"));
        when(runs.listPendingDeployments()).thenAnswer(invocation -> {
            first.complete(Thread.currentThread());
            throw new IllegalStateException("unavailable");
        }).thenAnswer(invocation -> {
            next.complete(Thread.currentThread());
            return List.of(broken, run);
        });

        service.tick();
        assertThat(first.get(5, TimeUnit.SECONDS).join(Duration.ofSeconds(5))).isTrue();
        service.tick();
        assertThat(next.get(5, TimeUnit.SECONDS).join(Duration.ofSeconds(5))).isTrue();

        verify(runs, times(2)).listPendingDeployments();
        verify(runs).selectById("bad");
        verify(runs).updateDeployment(eq("r"), eq("WAITING"), eq("SKIPPED"), anyString(), isNull());
    }
}
