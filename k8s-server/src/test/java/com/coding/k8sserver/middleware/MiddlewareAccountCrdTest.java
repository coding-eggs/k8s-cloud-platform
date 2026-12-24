package com.coding.k8sserver.middleware;

import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** 从当前组件目录选中的 Chart 验证账号接口，避免模拟服务与适配器一起沿用已移除的版本。 */
class MiddlewareAccountCrdTest {
    @Test
    void kafkaAndUserApisAreServedByTheBundledStrimziChart() throws IOException {
        servedVersion("kafka", "crds/040-Crd-kafka.yaml", KafkaMiddlewareAdapter.KAFKA);
        var user = servedVersion("kafka", "crds/044-Crd-kafkauser.yaml", KafkaUserAdapter.USER_CRD);
        assertThat(KafkaUserAdapter.userCr("alice", "orders").getApiVersion())
                .isEqualTo("kafka.strimzi.io/" + user.path("name").asString());
    }

    @Test
    void databaseRoleSupportsExplicitDeletionAndDefaultsToRetention() throws IOException {
        var role = servedVersion("postgresql", "templates/crds/crds.yaml", PostgresqlUserAdapter.ROLE_CRD);
        var policy = role.at("/schema/openAPIV3Schema/properties/spec/properties/databaseRoleReclaimPolicy");
        assertThat(policy.path("default").asString()).isEqualTo("retain");
        assertThat(policy.path("enum").values()).extracting(value -> value.asString()).contains("delete");
    }

    private static JsonNode servedVersion(String code, String file, CustomResourceDefinitionContext context)
            throws IOException {
        var entry = new MiddlewareOperatorCatalog().require(code);
        var chart = Path.of("src/main/resources/charts/middleware", code, entry.chartVersion(), "chart");
        var name = context.getPlural() + "." + context.getGroup();
        for (var doc : Files.readString(chart.resolve(file)).split("(?m)^---\\s*$")) {
            if (!doc.contains("name: " + name)) {
                continue;
            }
            var crd = YAMLMapper.builder().build().readTree(doc);
            assertThat(crd.at("/metadata/name").asString()).isEqualTo(name);
            for (var version : crd.at("/spec/versions")) {
                if (version.path("served").asBoolean() && context.getVersion().equals(version.path("name").asString())) {
                    return version;
                }
            }
        }
        throw new AssertionError(name + " API version not served: " + context.getVersion());
    }
}
