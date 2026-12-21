package com.coding.k8sserver.middleware;

import com.coding.common.models.k8s.dto.PolicyRuleDTO;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

class MiddlewareTenantRbacTest {
    private record Template(List<PolicyRuleDTO> rules) {}

    @Test
    void builtInTenantRulesCoverInstanceAndAccessoryLifecycle() throws IOException {
        String sql = Files.readString(Path.of("../platform-data/src/main/resources/db/install.sql"));
        var row = Pattern.compile("\\('builtin_tenant_ns_admin',\\s*'[^']*',\\s*'[^']*',\\s*'([^']+)'").matcher(sql);
        assertThat(row.find()).as("内置租户模板").isTrue();
        var rules = JsonMapper.builder().build().readValue(row.group(1), Template.class).rules();
        List<MiddlewareAdapter> adapters = List.of(new ElasticsearchMiddlewareAdapter(),
                new KafkaMiddlewareAdapter(), new RedisMiddlewareAdapter(), new MysqlMiddlewareAdapter(),
                new PostgresqlMiddlewareAdapter(), new RabbitmqMiddlewareAdapter(), new MilvusMiddlewareAdapter());
        for (var adapter : adapters) {
            var resources = Stream.concat(adapter.contexts().stream(), adapter.accessoryContexts().stream());
            for (var crd : resources.toList()) {
                var verbs = rules.stream()
                        .filter(rule -> rule.getApiGroups().contains(crd.getGroup())
                                && rule.getResources().contains(crd.getPlural()))
                        .flatMap(rule -> rule.getVerbs().stream()).toList();
                if (!verbs.contains("*")) {
                    assertThat(verbs).as("%s/%s", crd.getGroup(), crd.getPlural())
                            .contains("get", "create", "patch", "delete");
                }
            }
        }
    }
}
