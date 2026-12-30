package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentUninstallCheck;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.install.ComponentInstallHandler;
import com.coding.platformapi.components.install.CsiNfsInstallHandler;
import com.coding.platformapi.components.install.InstallTelemetry;
import com.coding.platformapi.components.install.OtelInstallHandler;
import com.coding.platformapi.components.install.PrometheusInstallHandler;
import com.coding.platformapi.components.install.TektonInstallHandler;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.models.ComponentUninstallPreview;
import com.coding.platformapi.services.ComponentOperationGuard.Watch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 用实际操作表映射核对成功卸载边界、回填基线和原始操作历史。 */
class ComponentOperationHistoryTest {
    private PlatformComponentOperationMapper mapper;
    private JdbcTemplate jdbc;
    private K8sClusterMapper clusterRows;
    private DriverManagerDataSource dataSource;

    @EnableTransactionManagement
    static class TransactionSupport {}

    @BeforeEach
    void setup() throws Exception {
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        jdbc = new JdbcTemplate(dataSource);
        jdbc.execute("""
                create table platform_component_operation (
                  id bigint auto_increment primary key, cluster_id varchar, component_code varchar,
                  `action` varchar, profile varchar, from_version varchar, to_version varchar, release_names varchar,
                  values_snapshot varchar, `status` varchar, message varchar, log_tail varchar, `operator` varchar,
                  started_at timestamp, finished_at timestamp, running_lock varchar)
                """);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(dataSource);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformComponentOperationMapper.xml"),
                new ClassPathResource("mapper/k8s/K8sClusterMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        mapper = session.getMapper(PlatformComponentOperationMapper.class);
        clusterRows = session.getMapper(K8sClusterMapper.class);
    }

    @Test
    void successfulRemovalEndsThePreviousInstallationButRemainsVisibleInHistory() {
        add("INSTALL", "SUCCESS");
        add("UPGRADE", "FAILED");
        add("UNINSTALL", "SUCCESS");
        add("REUSE", "SUCCESS");
        add("UNINSTALL", "CANCELED");

        assertThat(mapper.selectLatestSuccess("c", "longhorn").getId()).isEqualTo(3L);
        assertThat(mapper.selectLatestSuccesses("c")).extracting(PlatformComponentOperation::getId).containsExactly(3L);
        assertThat(mapper.selectLatestPerComponent("c")).extracting(PlatformComponentOperation::getId)
                .containsExactly(5L);
        assertThat(mapper.countAttempted("c", "longhorn")).isZero();
        assertThat(mapper.selectLatestAttempt("c", "longhorn")).isNull();
        assertThat(mapper.selectLatestAttempts("c")).isEmpty();
    }

    @Test
    void failedRemovalDoesNotHideTheNewFailedInstallOrRestoreTheOldOne() {
        add("EDIT", "SUCCESS");
        add("UNINSTALL", "SUCCESS");
        add("INSTALL", "FAILED");
        add("UNINSTALL", "FAILED");
        add("UNINSTALL", "UNKNOWN");
        // 其他集群和组件的卸载不能截断本次安装历史。
        jdbc.update("insert into platform_component_operation(cluster_id,component_code,`action`,`status`) values "
                + "('other','longhorn','UNINSTALL','SUCCESS'), ('c','other','UNINSTALL','SUCCESS')");

        assertThat(mapper.selectLatestAttempt("c", "longhorn").getId()).isEqualTo(3L);
        assertThat(mapper.selectLatestAttempts("c")).extracting(PlatformComponentOperation::getId)
                .containsExactly(3L);
        assertThat(mapper.countAttempted("c", "longhorn")).isEqualTo(1);
        add("UPGRADE", "SUCCESS");
        add("EDIT", "FAILED");
        assertThat(mapper.countAttempted("c", "longhorn")).isEqualTo(3);
        assertThat(mapper.selectLatestSuccess("c", "longhorn").getId()).isEqualTo(8L);
        assertThat(mapper.selectLatestAttempt("c", "longhorn").getId()).isEqualTo(9L);
    }

    @Test
    void reuseAndCanceledFirstInstallAloneDoNotProvePlatformOwnership() {
        add("REUSE", "SUCCESS");
        add("INSTALL", "CANCELED");
        assertThat(mapper.countAttempted("c", "longhorn")).isZero();
        // 取消仍允许找回用户输入，不能成为卸载依据。
        assertThat(mapper.selectLatestAttempt("c", "longhorn").getId()).isEqualTo(2L);
    }

    /** 两个连接同时使用各自的预检结果。既验证同组件重复提交，也验证安装使用者与卸载前置的竞争。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyOneConcurrentSubmissionCommits(boolean sameComponent) throws Exception {
        jdbc.execute("create table k8s_cluster(cluster_id varchar primary key)");
        jdbc.update("insert into k8s_cluster values ('c')");
        ComponentRecipe base = ComponentRecipe.builder("BUSINESS", List.of())
                .supportedActions(Set.of(ComponentAction.UNINSTALL)).build();
        ComponentRecipe app = ComponentRecipe.builder("BUSINESS", List.of()).requires(List.of("base")).build();
        ComponentRecipeCatalog catalog = mock();
        when(catalog.codes()).thenReturn(Set.of("base", "app"));
        when(catalog.recipeOf("base", "BUSINESS")).thenReturn(base);
        when(catalog.recipeOf("app", "BUSINESS")).thenReturn(app);
        ClusterService clusters = mock();
        when(clusters.requireProfile("c")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isTrue();
            return "BUSINESS";
        });
        ClusterComponentService components = mock();
        when(components.probeDependencies("c")).thenAnswer(invocation -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            ComponentStatusDTO ready = new ComponentStatusDTO();
            ready.setCode("base");
            ready.setState("INSTALLED_HEALTHY");
            ComponentStatusDTO absent = new ComponentStatusDTO();
            absent.setCode("app");
            absent.setState("NOT_INSTALLED");
            return List.of(ready, absent);
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
             ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
            context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
            context.registerBean(ComponentOperationGuard.class,
                    () -> new ComponentOperationGuard(mapper, clusterRows, catalog, clusters, components));
            context.register(TransactionSupport.class);
            context.refresh();
            ComponentOperationGuard guard = context.getBean(ComponentOperationGuard.class);
            Watch uninstall = guard.observe("c", "base", base, true);
            Watch competing = sameComponent ? guard.observe("c", "base", base, true)
                    : guard.observe("c", "app", app, false);
            CyclicBarrier barrier = new CyclicBarrier(2);
            Future<Boolean> first = workers.submit(() -> register(guard, uninstall, barrier));
            Future<Boolean> second = workers.submit(() -> register(guard, competing, barrier));

            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
            assertThat(mapper.selectLatestPerComponent("c")).hasSize(1);
            assertThat(jdbc.queryForObject("select count(*) from platform_component_operation", Integer.class)).isOne();
        }
    }

    private boolean register(ComponentOperationGuard guard, Watch watch, CyclicBarrier barrier) throws Exception {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setClusterId("c");
        op.setProfile("BUSINESS");
        op.setComponentCode(watch.code());
        op.setAction(watch.uninstall() ? "UNINSTALL" : "INSTALL");
        op.setStatus("PENDING");
        barrier.await(5, TimeUnit.SECONDS);
        try {
            assertThat(guard.insert(op, watch)).isOne();
            // 代理方法返回时已经提交，工作线程可用新连接立刻读取。
            assertThat(mapper.selectByPrimaryKey(op.getId()).getStatus()).isEqualTo("PENDING");
            return true;
        } catch (CloudPlatformException conflict) {
            assertThat(conflict).hasMessageContaining("变化");
            return false;
        }
    }

    /** 数据库画布本身就是依赖。另一集群的记录和已完成的历史运行不妨碍当前集群卸载。 */
    @Test
    void tektonChecksAllNamespacesEvenWithoutAClusterPipelineObject() {
        jdbc.execute("create table platform_pipeline(cluster_id varchar, namespace varchar, name varchar)");
        jdbc.execute("create table platform_pipeline_run(cluster_id varchar, namespace varchar, run_name varchar,"
                + " status varchar, deploy_status varchar)");
        jdbc.update("insert into platform_pipeline values ('elsewhere','tenant-a','foreign')");
        jdbc.update("insert into platform_pipeline_run values ('c','tenant-a','archived','SUCCEEDED',null)");
        jdbc.update("insert into platform_pipeline_run values ('elsewhere','tenant-b','active','RUNNING',null)");
        ComponentUninstallService service = preflight("tekton", "platform-tekton-operator", TektonInstallHandler.class);
        ComponentUninstallPreview.Query query = new ComponentUninstallPreview.Query("c", "tekton");
        assertThat(service.preview(query).blockReason()).isNull();

        jdbc.update("insert into platform_pipeline_run values ('c','tenant-b','job','RUNNING',null)");
        assertThat(service.preview(query).blockReason()).contains("tenant-b/job");
        jdbc.update("update platform_pipeline_run set status='SUCCEEDED',deploy_status='DEPLOYING' where run_name='job'");
        assertThat(service.preview(query).blockReason()).contains("tenant-b/job");
        jdbc.update("update platform_pipeline_run set deploy_status='SUCCEEDED' where run_name='job'");
        assertThat(service.preview(query).blockReason()).isNull();

        jdbc.update("insert into platform_pipeline values ('c','tenant-a','draft')");
        ComponentUninstallPreview blocked = service.preview(query);
        assertThat(blocked.blockReason()).contains("tenant-a/draft");
        assertThat(blocked.revision()).isNull();
        assertThat(mapper.selectLatestPerComponent("c")).hasSize(1);
    }

    /** 未发布、缩容、失败的配置也能引用组件，已软删除和其他集群的配置不占用本集群。 */
    @ParameterizedTest
    @ValueSource(strings = {"storageClass", "inline", "middlewareStorage", "tracing", "serviceTracing", "logs", "sdkLogs", "metrics",
            "middlewareMetrics", "malformed"})
    void draftsAndMiddlewareProtectConfiguredDependencies(String use) {
        createConsumers();
        String code = switch (use) {
            case "tracing", "serviceTracing", "logs", "sdkLogs" -> "otel-operator";
            case "metrics", "middlewareMetrics" -> "prometheus-operator";
            default -> "csi-driver-nfs";
        };
        Class<?> handler = switch (code) {
            case "otel-operator" -> OtelInstallHandler.class;
            case "prometheus-operator" -> PrometheusInstallHandler.class;
            default -> CsiNfsInstallHandler.class;
        };
        String name = "prometheus-operator".equals(code) ? "platform-kps" : "platform-" + code;
        ComponentUninstallService service = preflight(code, name, handler);
        ComponentUninstallPreview.Query query = new ComponentUninstallPreview.Query("c", code);
        assertThat(service.preview(query).blockReason()).isNull();

        String desired = switch (use) {
            case "storageClass" -> "{\"port\":80,\"persistenceEnabled\":true,\"storageClass\":\"nfs-csi\"}";
            case "inline" -> "{\"volumes\":[{\"name\":\"v\",\"type\":\"csi\",\"csi\":{\"driver\":\"nfs.csi.k8s.io\"}}]}";
            case "tracing" -> "{\"tracing\":true}";
            case "serviceTracing" -> "{\"otel\":{\"tracing\":true}}";
            case "sdkLogs" -> "{\"otel\":{\"logs\":true}}";
            case "logs" -> "{\"otel\":{\"logs\":true,\"logMode\":\"file\"}}";
            case "metrics" -> "{\"port\":80,\"metricsEnabled\":true}";
            case "middlewareStorage" -> "{\"storageSize\":\"20Gi\",\"storageClass\":\"nfs-csi\"}";
            case "middlewareMetrics" -> "{\"metricsEnabled\":true}";
            case "malformed" -> "private-invalid-field";
            default -> throw new AssertionError(use);
        };
        if (use.startsWith("middleware")) {
            jdbc.update("update platform_middleware_instance set spec_json=? where cluster_id='c'", desired);
        } else if ("tracing".equals(use)) {
            jdbc.update("update platform_application set settings_json=? where id='a'", desired);
        } else {
            jdbc.update("update platform_app_service set desired_json=? where app_id='a'", desired);
        }
        ComponentUninstallPreview blocked = service.preview(query);
        assertThat(blocked.blockReason()).isNotBlank().doesNotContain("private-", "password", "example.test");
        assertThat(blocked.revision()).isNull();
        if (!"malformed".equals(use)) {
            assertThat(blocked.blockReason()).contains("tenant-b/");
        }
        jdbc.update("update platform_application set deleted_at=current_timestamp where id='a'");
        jdbc.update("update platform_middleware_instance set deleted_at=current_timestamp where cluster_id='c'");
        assertThat(service.preview(query).blockReason()).isNull();
    }

    private void createConsumers() {
        jdbc.execute("create table platform_application(id varchar, cluster_id varchar, namespace varchar,"
                + " name varchar, settings_json varchar, deleted_at timestamp)");
        jdbc.execute("create table platform_app_service(app_id varchar, service_key varchar, desired_json varchar,"
                + " pending_delete boolean)");
        jdbc.execute("create table platform_middleware_instance(cluster_id varchar, namespace varchar, name varchar,"
                + " spec_json varchar, deleted_at timestamp)");
        jdbc.update("insert into platform_application values ('a','c','tenant-b','draft',null,null),"
                + "('b','other','tenant-b','draft','private-invalid-field',null)");
        // 已关闭功能时，存留的存储类字段、语言、采样参数和未提供服务端口的指标开关不能误拦。
        jdbc.update("insert into platform_app_service values ('a','work',?,false),('b','work','private-invalid',false)",
                "{\"storageClass\":\"nfs-csi\",\"persistenceEnabled\":false,\"metricsEnabled\":true,"
                        + "\"otel\":{\"language\":\"java\",\"logs\":false}}");
        jdbc.update("insert into platform_middleware_instance values ('c','tenant-b','redis','{}',null),"
                + "('other','tenant-b','redis','private-invalid-field',null)");
    }

    /** 预检使用真实的配方、处理器及 MyBatis 查询，只隔离集群现场和凭据依赖。 */
    private ComponentUninstallService preflight(String code, String release, Class<?> handlerType) {
        PlatformComponentOperation installed = new PlatformComponentOperation();
        installed.setClusterId("c");
        installed.setComponentCode(code);
        installed.setAction("INSTALL");
        installed.setStatus("SUCCESS");
        installed.setProfile("BUSINESS");
        installed.setReleaseNames("[\"" + release + "\"]");
        assertThat(mapper.insert(installed)).isOne();
        ComponentRecipeCatalog catalog = new ComponentRecipeCatalog();
        ClusterService clusters = mock();
        when(clusters.requireProfile("c")).thenReturn("BUSINESS");
        when(clusters.requireName("c")).thenReturn("example");
        K8sComponentClient client = mock();
        when(client.uninstallPreflight(eq("c"), eq(code), any()))
                .thenReturn(new ComponentUninstallCheck("a".repeat(64), null));
        ComponentOperationGuard guard = new ComponentOperationGuard(mapper, clusterRows, catalog, clusters, mock());
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getBeanFactory().registerSingleton("operations", mapper);
            context.getBeanFactory().registerSingleton("client", client);
            context.getBeanFactory().registerSingleton("k8s", mock(K8sClient.class));
            context.getBeanFactory().registerSingleton("objects", mock(ObjectStorageService.class));
            context.getBeanFactory().registerSingleton("tenants", mock(TenantService.class));
            context.getBeanFactory().registerSingleton("telemetry", mock(InstallTelemetry.class));
            context.register(handlerType);
            context.refresh();
            return new ComponentUninstallService(mapper, client, catalog, clusters,
                    context.getBeansOfType(ComponentInstallHandler.class), guard);
        }
    }

    private void add(String action, String status) {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setClusterId("c");
        op.setComponentCode("longhorn");
        op.setAction(action);
        op.setStatus(status);
        assertThat(mapper.insert(op)).isOne();
    }
}
