package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.k8sserver.KubernetesApiFixture;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MiddlewareUserOwnershipTest {
    private static final MiddlewareUserRef INSTANCE = new MiddlewareUserRef("orders", "demo", "instance");
    private static final String SECRETS = "/api/v1/namespaces/demo/secrets/";
    private static final String KAFKA = "/apis/kafka.strimzi.io/v1beta2/namespaces/demo/";
    private static final String ROLES = "/apis/postgresql.cnpg.io/v1/namespaces/demo/databaseroles";
    private static final Map<String, Object> OK = Map.of("kind", "Status", "apiVersion", "v1", "status", "Success");

    @Test
    void kafkaCannotResetOrRemoveAnotherInstancesUser() throws IOException {
        try (var api = new KubernetesApiFixture()) {
            var kafka = new KafkaUserAdapter();
            var path = KAFKA + "kafkausers/alice";
            api.get(KAFKA + "kafkas/orders", Map.of("spec", Map.of("kafka", Map.of("listeners",
                    List.of(Map.of("authentication", Map.of("type", "scram-sha-512")))))));
            api.get(SECRETS + "bob", Map.of("data", Map.of("password", "eA==")));
            assertThatThrownBy(() -> kafka.create(api.client, INSTANCE, "bob", "unused", "client"))
                    .hasMessageContaining("同名 Secret");
            assertThat(api.written("PATCH", KAFKA + "kafkausers/bob")).isNull();
            api.get(SECRETS + "orders-users", Map.of("data", Map.of("alice", "eA==")));
            api.get(path, KafkaUserAdapter.userCr("alice", "other"));
            assertThatThrownBy(() -> kafka.changePassword(api.client, INSTANCE, "alice", "changed"))
                    .isInstanceOf(CloudPlatformException.class);
            assertThatThrownBy(() -> kafka.drop(api.client, INSTANCE, "alice"))
                    .isInstanceOf(CloudPlatformException.class);
            assertThat(api.written("DELETE", path)).isNull();
            api.get(path, KafkaUserAdapter.userCr("alice", "orders"));
            api.write("DELETE", path, 200, OK);
            kafka.drop(api.client, INSTANCE, "alice");
            assertThat(api.written("DELETE", path)).isNotNull();
        }
    }

    @Test
    void postgresRequiresTheExpectedClusterAndCredentialBeforeChangingAnAccount() throws IOException {
        try (var api = new KubernetesApiFixture()) {
            var pg = new PostgresqlUserAdapter();
            var path = ROLES + "/alice";
            var secret = SECRETS + "orders-user-alice";
            var own = PostgresqlUserAdapter.databaseRole("alice", "orders", "orders-user-alice", "只读");
            api.get(ROLES, Map.of("items", List.of(own,
                    PostgresqlUserAdapter.databaseRole("bob", "other", "other-user-bob", "只读"))));
            assertThat(pg.list(api.client, INSTANCE)).extracting("username").containsExactly("app", "alice");
            for (var foreign : List.of(
                    PostgresqlUserAdapter.databaseRole("alice", "other", "orders-user-alice", "只读"),
                    PostgresqlUserAdapter.databaseRole("alice", "orders", "other-user-alice", "只读"))) {
                api.get(path, foreign);
                assertThatThrownBy(() -> pg.drop(api.client, INSTANCE, "alice"))
                        .isInstanceOf(CloudPlatformException.class);
                assertThatThrownBy(() -> pg.changePassword(api.client, INSTANCE, "alice", "changed"))
                        .isInstanceOf(CloudPlatformException.class);
            }
            api.get(path, own);
            api.get(secret, Map.of("data", Map.of("username", "Ym9i")));
            assertThatThrownBy(() -> pg.drop(api.client, INSTANCE, "alice")).isInstanceOf(CloudPlatformException.class);
            assertThatThrownBy(() -> pg.changePassword(api.client, INSTANCE, "alice", "changed"))
                    .isInstanceOf(CloudPlatformException.class);
            assertThat(api.written("PUT", path)).isNull();
            assertThat(api.written("PUT", secret)).isNull();
            assertThat(api.written("DELETE", secret)).isNull();
            api.get(secret, Map.of("data", Map.of("username", "YWxpY2U=")));
            api.write("PUT", path, 200, own);
            api.write("DELETE", secret, 200, OK);
            pg.drop(api.client, INSTANCE, "alice");
            assertThat(api.written("PUT", path)).contains("absent");
            assertThat(api.written("DELETE", secret)).isNotNull();
        }
    }
}
