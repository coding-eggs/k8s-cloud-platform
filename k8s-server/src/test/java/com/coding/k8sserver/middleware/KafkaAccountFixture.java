package com.coding.k8sserver.middleware;

import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 用实际 HTTP 请求体刷新后续 GET，模拟跨请求保留的 KafkaUser、Operator 凭据和平台登记。 */
final class KafkaAccountFixture implements AutoCloseable {
    static final String KAFKA = "/apis/kafka.strimzi.io/v1/namespaces/demo/";
    static final String USERS = KAFKA + "kafkausers";
    static final String USER = USERS + "/alice";
    static final String SECRETS = "/api/v1/namespaces/demo/secrets";
    static final String CREDENTIAL = SECRETS + "/alice";
    static final String PLATFORM = SECRETS + "/orders-users";
    static final String GENERATED = "operator-generated";
    static final MiddlewareUserRef INSTANCE = new MiddlewareUserRef("orders", "demo", "instance");
    private final KubernetesSerialization json = new KubernetesSerialization();
    final KubernetesApiFixture api = new KubernetesApiFixture();
    final AtomicInteger creates = new AtomicInteger();
    final AtomicInteger deletes = new AtomicInteger();
    private final AtomicInteger versions = new AtomicInteger(1);
    volatile GenericKubernetesResource user;
    volatile Secret platform;
    volatile Runnable onCreate = () -> provision(GENERATED);
    volatile Runnable onDelete = this::removeOld;
    volatile Runnable onSave = () -> {};

    KafkaAccountFixture(boolean reset) throws IOException {
        cluster("cluster-1");
        api.get(USERS, Map.of("items", List.of()));
        api.post(USERS, Map.of("metadata", Map.of("uid", "new-1")));
        api.afterWrite("POST", USERS, () -> created(api.posted(USERS)));
        api.write("DELETE", USER, 200, Map.of("kind", "Status", "apiVersion", "v1", "status", "Success"));
        api.afterWrite("DELETE", USER, () -> {
            deletes.incrementAndGet();
            onDelete.run();
        });
        api.post(SECRETS, version(2));
        api.afterWrite("POST", SECRETS, () -> saved(api.posted(SECRETS)));
        api.write("PUT", PLATFORM, 200, version(2));
        api.afterWrite("PUT", PLATFORM, () -> saved(api.written("PUT", PLATFORM)));
        if (reset) {
            setUser(KafkaUserAdapter.userCr("alice", "orders"), "old-1");
            provision("old");
            setPlatform(new SecretBuilder().withNewMetadata().withName("orders-users").withResourceVersion("1")
                    .addToLabels("platform.coding/managed-by", "middleware").endMetadata()
                    .addToData("alice", "b2xk").addToData("role.alice", "Y2xpZW50").addToData("bob", "Yg==").build());
        }
    }

    MiddlewareUserService service() {
        MiddlewareClients clients = mock(MiddlewareClients.class);
        when(clients.namespaced("tenant", "c", "demo")).thenReturn(api.client);
        return new MiddlewareUserService(List.of(new KafkaUserAdapter()), clients);
    }

    void cluster(String uid) {
        api.get(KAFKA + "kafkas/orders", Map.of("metadata", Map.of("uid", uid),
                "spec", Map.of("kafka", Map.of("listeners", KafkaMiddlewareAdapter.listeners()))));
    }

    void setUser(GenericKubernetesResource value, String uid) {
        user = value;
        user.getMetadata().setUid(uid);
        user.getMetadata().setResourceVersion("user-version");
        api.get(USER, user);
        api.get(USERS, Map.of("items", List.of(user)));
    }

    void removeOld() {
        user = null;
        api.absent(USER);
        api.absent(CREDENTIAL);
        api.get(USERS, Map.of("items", List.of()));
    }

    void provision(String value) {
        api.get(CREDENTIAL, credential(value, user.getMetadata().getUid()));
    }

    static Secret credential(String value, String uid) {
        return new SecretBuilder().withNewMetadata().withName("alice").addToLabels("strimzi.io/cluster", "orders")
                .addNewOwnerReference().withApiVersion("kafka.strimzi.io/v1").withKind("KafkaUser")
                .withName("alice").withUid(uid).endOwnerReference().endMetadata()
                .addToData("password", Base64.getEncoder().encodeToString(value.getBytes(StandardCharsets.UTF_8))).build();
    }

    void setPlatform(Secret secret) {
        platform = secret;
        api.get(PLATFORM, secret);
    }

    private void created(String body) {
        setUser(json.unmarshal(body, GenericKubernetesResource.class), "new-" + creates.incrementAndGet());
        api.post(USERS, Map.of("metadata", Map.of("uid", "new-" + (creates.get() + 1))));
        onCreate.run();
    }

    private static Map<String, Object> version(int version) {
        return Map.of("metadata", Map.of("resourceVersion", Integer.toString(version)));
    }

    private void saved(String body) {
        Secret updated = json.unmarshal(body, Secret.class);
        updated.getMetadata().setResourceVersion(Integer.toString(versions.incrementAndGet()));
        setPlatform(updated);
        api.write("PUT", PLATFORM, 200, version(versions.get() + 1));
        onSave.run();
    }

    @Override
    public void close() {
        api.close();
    }
}
