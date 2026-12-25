package com.coding.k8sserver.middleware;

import com.coding.k8sserver.TenantRbacRules;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证中间件及其关联资源所需的租户权限。 */
class MiddlewareTenantRbacTest {

    @Test
    void accountProvisioningAndRemovalUseTheOperationsOfEachAdapter() throws IOException {
        TenantRbacRules rules = TenantRbacRules.installed();
        CustomResourceDefinitionContext kafka = KafkaUserAdapter.USER_CRD;
        rules.require(kafka.getGroup(), kafka.getPlural(), "get", "list", "create", "patch", "delete");
        CustomResourceDefinitionContext pg = PostgresqlUserAdapter.ROLE_CRD;
        rules.require(pg.getGroup(), pg.getPlural(), "get", "list", "create", "patch", "update", "delete");
        assertThat(rules.allows(pg.getGroup(), pg.getPlural(), "deletecollection")).isFalse();
    }

    @Test
    void builtInTenantRulesCoverInstanceAndAccessoryLifecycle() throws IOException {
        TenantRbacRules rules = TenantRbacRules.installed();
        List<MiddlewareAdapter> adapters = List.of(new ElasticsearchMiddlewareAdapter(),
                new KafkaMiddlewareAdapter(), new RedisMiddlewareAdapter(), new MysqlMiddlewareAdapter(),
                new PostgresqlMiddlewareAdapter(), new RabbitmqMiddlewareAdapter(), new MilvusMiddlewareAdapter());
        for (MiddlewareAdapter adapter : adapters) {
            Stream<CustomResourceDefinitionContext> resources =
                    Stream.concat(adapter.contexts().stream(), adapter.accessoryContexts().stream());
            for (CustomResourceDefinitionContext crd : resources.toList()) {
                rules.require(crd.getGroup(), crd.getPlural(), "get", "create", "patch", "delete");
            }
        }
    }
}
