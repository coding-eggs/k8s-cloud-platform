package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证中间件账号操作的实例归属。 */
class MiddlewareUserOwnershipTest {
    private static final MiddlewareUserRef INSTANCE = new MiddlewareUserRef("orders", "demo", "instance");
    private static final String SECRETS = "/api/v1/namespaces/demo/secrets/";
    private static final String KAFKA = "/apis/kafka.strimzi.io/v1/namespaces/demo/";
    private static final String ROLES = "/apis/postgresql.cnpg.io/v1/namespaces/demo/databaseroles";
    private static final Map<String, Object> OK = Map.of("kind", "Status", "apiVersion", "v1", "status", "Success");

    @Test
    void kafkaUsesTheServedApiForListingCreatingAndResettingAnAccount() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KafkaUserAdapter kafka = new KafkaUserAdapter();
            GenericKubernetesResource user = KafkaUserAdapter.userCr("alice", "orders");
            String path = KAFKA + "kafkausers/alice";
            api.get(KAFKA + "kafkas/orders", Map.of("spec", Map.of("kafka",
                    Map.of("listeners", KafkaMiddlewareAdapter.listeners()))));
            api.write("PATCH", path, 201, user);
            api.afterWrite("PATCH", path, () -> {
                api.get(path, user);
                api.get(SECRETS + "alice", Map.of("metadata", Map.of("labels", user.getMetadata().getLabels()),
                        "data", Map.of("password", api.written("DELETE", path) == null ? "YQ==" : "Yg==")));
            });
            assertThat(kafka.create(api.client, INSTANCE, "alice", "unused", "client")).isEqualTo("a");
            assertThat(api.written("PATCH", path)).contains("kafka.strimzi.io/v1").doesNotContain("v1beta2");
            api.get(KAFKA + "kafkausers", Map.of("items", List.of(user)));
            api.get(SECRETS + "orders-users", Map.of("data", Map.of("alice", "YQ==")));
            assertThat(kafka.list(api.client, INSTANCE)).extracting("username").containsExactly("alice");
            api.write("DELETE", path, 200, OK);
            api.afterWrite("DELETE", path, () -> {
                api.absent(path);
                api.absent(SECRETS + "alice");
            });
            assertThat(kafka.changePassword(api.client, INSTANCE, "alice", "unused")).isEqualTo("b");
        }
    }

    @Test
    void kafkaCannotResetOrRemoveAnotherInstancesUser() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            KafkaUserAdapter kafka = new KafkaUserAdapter();
            String path = KAFKA + "kafkausers/alice";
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
    void postgresRotatesAnExistingPasswordAndEnablesReloadInTheSameUpdate() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            String name = "orders-user-alice";
            String path = SECRETS + name;
            api.get(ROLES + "/alice", PostgresqlUserAdapter.databaseRole("alice", "orders", name, "只读"));
            Map<String, Object> original = Map.of("metadata", Map.of("name", name, "resourceVersion", "71",
                            "labels", Map.of("team", "orders")),
                    "type", "kubernetes.io/basic-auth",
                    "data", Map.of("username", "YWxpY2U=", "password", "b2xk", "extra", "eA=="));
            api.get(path, original);
            api.write("PUT", path, 200, original);

            assertThat(new PostgresqlUserAdapter().changePassword(api.client, INSTANCE, "alice", "changed123"))
                    .isEqualTo("changed123");
            Secret updated = new KubernetesSerialization().unmarshal(api.written("PUT", path), Secret.class);
            assertThat(updated.getMetadata().getResourceVersion()).isEqualTo("71");
            assertThat(updated.getMetadata().getLabels()).containsEntry("cnpg.io/reload", "true")
                    .containsEntry("team", "orders");
            assertThat(updated.getType()).isEqualTo("kubernetes.io/basic-auth");
            assertThat(updated.getData()).containsEntry("username", "YWxpY2U=")
                    .containsEntry("password", "Y2hhbmdlZDEyMw==").containsEntry("extra", "eA==");
            assertThat(api.posted("/api/v1/namespaces/demo/secrets")).isNull();
        }
    }

    @Test
    void postgresRequiresTheExpectedClusterAndCredentialBeforeChangingAnAccount() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            PostgresqlUserAdapter pg = new PostgresqlUserAdapter();
            String path = ROLES + "/alice";
            String secret = SECRETS + "orders-user-alice";
            GenericKubernetesResource own =
                    PostgresqlUserAdapter.databaseRole("alice", "orders", "orders-user-alice", "只读");
            own.getMetadata().setResourceVersion("41");
            spec(own).put("databaseRoleReclaimPolicy", "retain");
            api.get(ROLES, Map.of("items", List.of(own,
                    PostgresqlUserAdapter.databaseRole("bob", "other", "other-user-bob", "只读"))));
            assertThat(pg.list(api.client, INSTANCE)).extracting("username").containsExactly("app", "alice");
            for (GenericKubernetesResource foreign : List.of(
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
            assertThat(api.written("DELETE", path)).isNull();
            assertThat(api.written("PUT", secret)).isNull();
            assertThat(api.written("DELETE", secret)).isNull();
            api.get(secret, Map.of("metadata", Map.of("name", "orders-user-alice", "resourceVersion", "71"),
                    "data", Map.of("username", "YWxpY2U=")));
            own.getMetadata().setResourceVersion("42");
            spec(own).put("databaseRoleReclaimPolicy", "delete");
            api.write("PUT", path, 200, own);
            api.write("DELETE", path, 202, OK);
            api.afterWrite("DELETE", path, () -> api.absent(path));
            api.write("DELETE", secret, 200, OK);
            pg.drop(api.client, INSTANCE, "alice");
            assertThat(api.written("PUT", path)).contains("databaseRoleReclaimPolicy", "delete", "present")
                    .doesNotContain("absent");
            assertThat(api.written("DELETE", path)).contains("42");
            assertThat(api.written("DELETE", secret)).contains("71");
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> spec(GenericKubernetesResource role) {
        return (Map<String, Object>) role.getAdditionalProperties().get("spec");
    }

    @Test
    void postgresKeepsCredentialsIfDeletionIsRejected() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            PostgresqlUserAdapter pg = new PostgresqlUserAdapter();
            String path = ROLES + "/alice";
            String secret = SECRETS + "orders-user-alice";
            GenericKubernetesResource own =
                    PostgresqlUserAdapter.databaseRole("alice", "orders", "orders-user-alice", "只读");
            spec(own).put("databaseRoleReclaimPolicy", "delete");
            own.getMetadata().setResourceVersion("14");
            api.get(path, own);
            api.get(secret, Map.of("data", Map.of("username", "YWxpY2U=")));
            api.write("DELETE", path, 403, Map.of("kind", "Status", "code", 403, "reason", "Forbidden"));
            assertThatThrownBy(() -> pg.drop(api.client, INSTANCE, "alice"))
                    .isInstanceOf(KubernetesClientException.class);
            assertThat(api.written("PUT", path)).isNull();
            assertThat(api.written("DELETE", path)).isNotNull();
            assertThat(api.written("DELETE", secret)).isNull();
        }
    }

    @Test
    void postgresDoesNotRemoveCredentialsAfterRoleReplacement() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            String path = ROLES + "/alice";
            String secret = SECRETS + "orders-user-alice";
            GenericKubernetesResource own =
                    PostgresqlUserAdapter.databaseRole("alice", "orders", "orders-user-alice", "只读");
            own.getMetadata().setResourceVersion("14");
            own.getMetadata().setUid("original");
            spec(own).put("databaseRoleReclaimPolicy", "delete");
            api.get(path, own);
            api.get(secret, Map.of("data", Map.of("username", "YWxpY2U=")));
            api.write("DELETE", path, 202, OK);
            api.afterWrite("DELETE", path, () -> api.get(path, Map.of("metadata", Map.of("uid", "replacement"))));
            assertThatThrownBy(() -> new PostgresqlUserAdapter().drop(api.client, INSTANCE, "alice"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("同名角色已重建");
            assertThat(api.written("DELETE", secret)).isNull();
        }
    }
}
