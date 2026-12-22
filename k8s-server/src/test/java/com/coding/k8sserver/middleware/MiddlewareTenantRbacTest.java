package com.coding.k8sserver.middleware;

import com.coding.k8sserver.TenantRbacRules;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class MiddlewareTenantRbacTest {

    @Test
    void accountProvisioningAndRemovalUseTheOperationsOfEachAdapter() throws IOException {
        var rules = TenantRbacRules.installed();
        var kafka = KafkaUserAdapter.USER_CRD;
        rules.require(kafka.getGroup(), kafka.getPlural(), "get", "list", "create", "patch", "delete");
        var pg = PostgresqlUserAdapter.ROLE_CRD;
        rules.require(pg.getGroup(), pg.getPlural(), "get", "list", "create", "patch", "update", "delete");
        assertThat(rules.allows(pg.getGroup(), pg.getPlural(), "deletecollection")).isFalse();
    }

    @Test
    void builtInTenantRulesCoverInstanceAndAccessoryLifecycle() throws IOException {
        var rules = TenantRbacRules.installed();
        List<MiddlewareAdapter> adapters = List.of(new ElasticsearchMiddlewareAdapter(),
                new KafkaMiddlewareAdapter(), new RedisMiddlewareAdapter(), new MysqlMiddlewareAdapter(),
                new PostgresqlMiddlewareAdapter(), new RabbitmqMiddlewareAdapter(), new MilvusMiddlewareAdapter());
        for (var adapter : adapters) {
            var resources = Stream.concat(adapter.contexts().stream(), adapter.accessoryContexts().stream());
            for (var crd : resources.toList()) {
                rules.require(crd.getGroup(), crd.getPlural(), "get", "create", "patch", "delete");
            }
        }
    }
}
