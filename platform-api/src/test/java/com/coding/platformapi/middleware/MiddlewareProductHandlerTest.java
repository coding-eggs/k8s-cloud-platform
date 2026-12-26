package com.coding.platformapi.middleware;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareExposeMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperatorMapper;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.install.ComponentInstallHandler;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.k8s.K8sMiddlewareClient;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import com.coding.platformapi.services.ApplicationReferenceGuard;
import com.coding.platformapi.services.ClusterComponentService;
import com.coding.platformapi.services.ClusterService;
import com.coding.platformapi.services.ComponentFeatureGuard;
import com.coding.platformapi.services.HarborRegistryService;
import com.coding.platformapi.services.IngressListenerSync;
import com.coding.platformapi.services.IngressPortService;
import com.coding.platformapi.services.MiddlewareExposeService;
import com.coding.platformapi.services.MiddlewareOwnership;
import com.coding.platformapi.services.MiddlewareService;
import com.coding.platformapi.services.NodePortAllocator;
import com.coding.platformapi.services.ObjectStorageService;
import com.coding.platformapi.services.StorageClassService;
import com.coding.platformapi.services.TenantService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.BeanDefinitionOverrideException;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 扫描生产包，以商店目录核对每个编码及实际类型，避免少装配或接错产品。 */
class MiddlewareProductHandlerTest {

    /** 只替换外围依赖，让两个服务的构造参数和全部产品处理器都由 Spring 装配。 */
    private static void registerServices(AnnotationConfigApplicationContext context) {
        context.setAllowBeanDefinitionOverriding(false);
        for (Class<?> type : List.of(PlatformMiddlewareInstanceMapper.class, PlatformMiddlewareOperationMapper.class,
                PlatformMiddlewareOperatorMapper.class, PlatformMiddlewareExposeMapper.class,
                PlatformTenantNamespaceMapper.class, RedisJsonCache.class, MetricsService.class,
                K8sMiddlewareClient.class, K8sAppClient.class, ObjectStorageService.class, StorageClassService.class,
                ClusterService.class, ClusterComponentService.class, MiddlewareOwnership.class,
                ApplicationReferenceGuard.class, ImageRegistryService.class, ComponentFeatureGuard.class,
                IngressPortService.class, IngressListenerSync.class, NodePortAllocator.class)) {
            context.getBeanFactory().registerSingleton(type.getName(), mock(type));
        }
        context.registerBean(JsonMapper.class, () -> JsonMapper.builder().build());
        context.register(MiddlewareService.class, MiddlewareExposeService.class);
        context.scan(MiddlewareProductHandler.class.getPackageName());
    }

    @Test
    void componentAndProductHandlersShareTheContextAndMatchTheirCatalogs() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerServices(context);
            // 两种处理器共享 Spring Bean 名空间，同时扫描才能发现跨目录的编码冲突。
            for (Class<?> type : List.of(PlatformComponentOperationMapper.class, K8sClient.class,
                    K8sComponentClient.class, HarborRegistryService.class, TenantService.class)) {
                context.getBeanFactory().registerSingleton(type.getName(), mock(type));
            }
            context.register(ComponentRecipeCatalog.class);
            context.scan(ComponentInstallHandler.class.getPackageName());
            context.refresh();

            // 分别对照生产配方和商店目录，不能混入另一类处理器。
            assertThat(context.getBeansOfType(ComponentInstallHandler.class).keySet())
                    .containsExactlyInAnyOrderElementsOf(context.getBean(ComponentRecipeCatalog.class).codes());
            Map<String, MiddlewareProductHandler> products = context.getBeansOfType(MiddlewareProductHandler.class);
            MiddlewareCatalog catalog = context.getBean(MiddlewareCatalog.class);
            Map<String, Class<?>> expected = Map.of(
                    "redis", RedisProductHandler.class, "mysql", MysqlProductHandler.class,
                    "postgresql", PostgresqlProductHandler.class, "rabbitmq", RabbitmqProductHandler.class,
                    "kafka", KafkaProductHandler.class, "nacos", NacosProductHandler.class,
                    "elasticsearch", ElasticsearchProductHandler.class, "milvus", MilvusProductHandler.class);
            assertThat(catalog.items()).extracting(MiddlewareCatalog.Item::code)
                    .containsExactlyInAnyOrderElementsOf(expected.keySet());
            assertThat(products.keySet()).containsExactlyInAnyOrderElementsOf(expected.keySet());
            for (MiddlewareCatalog.Item item : catalog.items()) {
                assertThat(products.get(item.code())).isExactlyInstanceOf(expected.get(item.code()));
                assertThat(catalog.chartBacked(item.code())).isEqualTo("nacos".equals(item.code()));
            }
            assertThat(products).doesNotContainKey("unknown");
        }
    }

    /** 同一份 ES 快照应同时影响应用连接和对外暴露，两个入口都必须拿到正确的处理器。 */
    @Test
    void bothServicesUseTheScannedElasticsearchHandler() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerServices(context);
            context.refresh();
            PlatformMiddlewareInstance row = new PlatformMiddlewareInstance();
            row.setId("id");
            row.setTenantId("tenant");
            row.setClusterId("cluster");
            row.setNamespace("demo");
            row.setCode("elasticsearch");
            row.setName("logs");
            row.setSpecJson("{\"tls\":false,\"kibana\":false}");
            PlatformMiddlewareInstanceMapper instances = context.getBean(PlatformMiddlewareInstanceMapper.class);
            when(instances.selectAccessibleById("id", "tenant")).thenReturn(row);

            MiddlewareService service = context.getBean(MiddlewareService.class);
            MiddlewareExposeService expose = context.getBean(MiddlewareExposeService.class);
            // 不启用 TLS 和 Kibana 时，连接页和可暴露端点都只剩 ES 的 HTTP 入口。
            assertThat(service.connection("id", "tenant").getEndpoints()).extracting(line -> line.value())
                    .containsExactly("http://logs-es-http.demo.svc.cluster.local:9200");
            assertThat(expose.list("id", "tenant").endpoints()).extracting(ep -> ep.target() + "/" + ep.protocol())
                    .containsExactly("logs-es-http:9200/HTTP");
        }
    }

    /** 产品在目录中但没有装配处理器时，创建应在资源检查、台账写入和集群调用前失败。 */
    @Test
    void missingHandlerFailsBeforeCreatingResources() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            registerServices(context);
            context.removeBeanDefinition("redis");
            context.refresh();
            MiddlewareCreateRequest request = new MiddlewareCreateRequest();
            request.setClusterId("cluster");
            request.setNamespace("demo");
            request.setCode("redis");
            request.setMode("STANDALONE");

            MiddlewareService service = context.getBean(MiddlewareService.class);
            assertThatThrownBy(() -> service.create(request, "alice", null))
                    .isInstanceOf(IllegalStateException.class).hasMessage("未注册中间件产品处理器：redis");
            verifyNoInteractions(context.getBean(PlatformMiddlewareInstanceMapper.class),
                    context.getBean(PlatformMiddlewareOperationMapper.class), context.getBean(K8sMiddlewareClient.class),
                    context.getBean(StorageClassService.class), context.getBean(ObjectStorageService.class));
        }
    }

    /** 遇到两个相同编码时不能让装配顺序决定由谁处理。 */
    @Test
    void duplicateProductIsRejected() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.setAllowBeanDefinitionOverriding(false);
            context.scan(MiddlewareProductHandler.class.getPackageName());
            // 模拟另一个产品误用了已由生产注解占用的 Bean 名。
            assertThatThrownBy(() -> context.registerBean("redis", MysqlProductHandler.class))
                    .isInstanceOf(BeanDefinitionOverrideException.class).hasMessageContaining("redis");
        }
    }
}
