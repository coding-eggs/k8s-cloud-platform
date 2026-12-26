package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.middleware.MiddlewareUserRules;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.helm.ChartBundle;
import com.coding.k8sserver.helm.HelmRunner;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

/** 通过生产包扫描验证所有实例、账号和 Helm 产品的实际装配，防止编码对调。 */
class MiddlewareLifecycleTest {
    private static final Map<String, Class<?>> OPERATORS = Map.of(
            "redis", RedisMiddlewareAdapter.class, "mysql", MysqlMiddlewareAdapter.class,
            "postgresql", PostgresqlMiddlewareAdapter.class, "rabbitmq", RabbitmqMiddlewareAdapter.class,
            "kafka", KafkaMiddlewareAdapter.class, "elasticsearch", ElasticsearchMiddlewareAdapter.class,
            "milvus", MilvusMiddlewareAdapter.class);

    private static final Map<String, Class<?>> ACCOUNTS = Map.of(
            "redis", RedisUserAdapter.class, "mysql", MysqlUserAdapter.class,
            "postgresql", PostgresqlUserAdapter.class, "rabbitmq", RabbitmqUserAdapter.class,
            "kafka", KafkaUserAdapter.class, "elasticsearch", ElasticsearchUserAdapter.class,
            "milvus", MilvusUserAdapter.class);

    @Test
    void registeredProductsMatchTheOperatorAndAccountCatalogs() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            // 外部依赖作为已创建的单例提供，避免 Spring 继续为测试替身注入数据库和集群连接。
            context.getBeanFactory().registerSingleton("resourceAccessResolver",
                    mock(ResourceAccessResolver.class));
            context.getBeanFactory().registerSingleton("kubernetesClientFactory",
                    mock(KubernetesClientFactory.class));
            context.getBeanFactory().registerSingleton("chartBundle",
                    mock(ChartBundle.class));
            context.getBeanFactory().registerSingleton("helmRunner",
                    mock(HelmRunner.class));
            context.scan(MiddlewareInstanceService.class.getPackageName());
            context.refresh();

            MiddlewareInstanceService instances = context.getBean(MiddlewareInstanceService.class);
            MiddlewareOperatorCatalog catalog = context.getBean(MiddlewareOperatorCatalog.class);
            assertThat(instances.codes()).containsExactlyInAnyOrder("redis", "mysql", "postgresql", "rabbitmq",
                    "kafka", "elasticsearch", "milvus", "nacos");
            assertThat(catalog.codes()).containsExactlyInAnyOrderElementsOf(OPERATORS.keySet());
            assertThat(context.getBeansOfType(MiddlewareAdapter.class).values())
                    .extracting(MiddlewareAdapter::code).containsExactlyInAnyOrderElementsOf(OPERATORS.keySet());
            for (String code : OPERATORS.keySet()) {
                OperatorLifecycle lifecycle = (OperatorLifecycle) instances.lifecycle(code);
                assertThat(lifecycle.adapter()).isExactlyInstanceOf(OPERATORS.get(code));
            }
            NacosLifecycle nacos = (NacosLifecycle) instances.lifecycle("nacos");
            assertThat(nacos.chart()).isSameAs(context.getBean(NacosChartInstaller.class));
            assertThatThrownBy(() -> instances.lifecycle("unknown")).isInstanceOf(CloudPlatformException.class)
                    .hasMessageContaining("不支持的中间件");

            // 账号支持范围独立验证，当前 Nacos 没有账号适配器。
            MiddlewareUserService users = context.getBean(MiddlewareUserService.class);
            assertThat(MiddlewareUserRules.SUPPORTED_CODES).containsExactlyInAnyOrderElementsOf(ACCOUNTS.keySet());
            assertThat(context.getBeansOfType(MiddlewareUserAdapter.class).values())
                    .extracting(MiddlewareUserAdapter::code).containsExactlyInAnyOrderElementsOf(ACCOUNTS.keySet());
            ACCOUNTS.forEach((code, type) -> assertThat(users.adapterFor(code)).isExactlyInstanceOf(type));
            assertThatThrownBy(() -> users.adapterFor("nacos")).isInstanceOf(CloudPlatformException.class);
        }
    }

    /** 不允许两个相同产品编码的实例实现覆盖彼此。 */
    @Test
    void duplicateInstanceCodeFailsRegistration() {
        MiddlewareAdapter redis = new RedisMiddlewareAdapter();
        assertThatThrownBy(() -> new MiddlewareInstanceService(mock(MiddlewareClients.class),
                mock(NacosChartInstaller.class), List.of(redis, redis))).isInstanceOf(IllegalStateException.class);
    }
}
