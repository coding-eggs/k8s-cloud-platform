package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Kafka：加第二个 SCRAM listener（不动 plain），用户 = KafkaUser CR。
 */
@SuppressWarnings("unchecked")
class KafkaUserAdapterTest {

    private final KafkaUserAdapter adapter = new KafkaUserAdapter();

    @Test
    void keepsPlainListenerAndAddsScramWithoutTouchingAuthorization() {
        List<Map<String, Object>> listeners = KafkaMiddlewareAdapter.listeners();

        assertThat(listeners).extracting(l -> l.get("name")).containsExactly("plain", "scram");
        assertThat(listeners.get(0)).containsEntry("port", 9092);
        assertThat(listeners.get(1)).containsEntry("port", 9093);
        assertThat((Map<String, Object>) listeners.get(1).get("authentication"))
                .containsEntry("type", "scram-sha-512");
    }

    @Test
    void userCrUsesScramAndBindsToTheClusterByLabel() {
        GenericKubernetesResource cr = KafkaUserAdapter.userCr("alice", "mw-kafka-abcdefgh");

        assertThat(cr.getKind()).isEqualTo("KafkaUser");
        assertThat(cr.getMetadata().getName()).isEqualTo("alice");
        // Strimzi 靠这个标签把用户挂到 Kafka 上；漏了永远不会生成凭据
        assertThat(cr.getMetadata().getLabels())
                .containsEntry("strimzi.io/cluster", "mw-kafka-abcdefgh");
        assertThat((Map<String, Object>) cr.getAdditionalProperties().get("spec"))
                .containsEntry("authentication", Map.of("type", "scram-sha-512"));
    }

    @Test
    void onlyTheClientRoleIsOfferedBecauseAuthorizationIsOff() {
        assertThat(adapter.roles(null, new MiddlewareUserRef("mw-kafka-abcdefgh", "demo", "mwi_1")))
                .containsExactly("client");
    }

    @Test
    void hasScramListenerReadsTheKafkaCr() {
        GenericKubernetesResource withScram = cr(Map.of("name", "scram", "port", 9093,
                "authentication", Map.of("type", "scram-sha-512")));
        GenericKubernetesResource plainOnly = cr(Map.of("name", "plain", "port", 9092, "tls", false));

        assertThat(KafkaUserAdapter.hasScramListener(withScram)).isTrue();
        assertThat(KafkaUserAdapter.hasScramListener(plainOnly)).isFalse();
        assertThat(KafkaUserAdapter.hasScramListener(new GenericKubernetesResource()))
                .isFalse();
    }

    private static GenericKubernetesResource cr(Map<String, Object> listener) {
        GenericKubernetesResource cr = new GenericKubernetesResource();
        cr.setAdditionalProperties(Map.of("spec",
                Map.of("kafka", Map.of("listeners", List.of(listener)))));
        return cr;
    }

    /** 创建后的同名 Secret 只有在集群标签匹配时才能作为本实例的口令返回。 */
    @Test
    void operatorGeneratedPasswordMustBelongToRequestedCluster() throws IOException {
        MiddlewareUserRef ref = new MiddlewareUserRef("kafka", "demo", "mwi_1");
        String users = "/apis/kafka.strimzi.io/v1/namespaces/demo/kafkausers/alice";
        String credential = "/api/v1/namespaces/demo/secrets/alice";
        Secret other = new SecretBuilder().withNewMetadata().addToLabels("strimzi.io/cluster", "other")
                .endMetadata().addToData("password", "dGVzdA==").build();
        Secret owned = new SecretBuilder(other).editMetadata().addToLabels("strimzi.io/cluster", "kafka")
                .endMetadata().build();

        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get("/apis/kafka.strimzi.io/v1/namespaces/demo/kafkas/kafka",
                    cr(Map.of("authentication", Map.of("type", "scram-sha-512"))));
            api.write("PATCH", users, 200, KafkaUserAdapter.userCr("alice", "kafka"));
            // 预检完成且 KafkaUser 已下发后，模拟同名但属于其他实例的 Secret。
            api.afterWrite("PATCH", users, () -> api.get(credential, other));
            assertThatThrownBy(() -> adapter.create(api.client, ref, "alice", "unused", "client"))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("同名 Secret 不属于当前 Kafka 实例");

            // 下一次创建返回 Operator 实际生成的口令。
            api.absent(credential);
            api.afterWrite("PATCH", users, () -> api.get(credential, owned));
            assertThat(adapter.create(api.client, ref, "alice", "unused", "client")).isEqualTo("test");
        }
    }
}
