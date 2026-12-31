package com.coding.k8sserver.middleware;

import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.StatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 用真实客户端检查共享凭据的写入条件，精确在首个快照返回后切换集群版本。 */
class UsersSecretConcurrencyTest {
    private static final String COLLECTION = "/api/v1/namespaces/demo/secrets";
    private static final String PATH = COLLECTION + "/orders-users";
    private static final String NS = "demo";
    private static final String INSTANCE = "orders";
    private static final Map<String, String> ALICE = UsersSecret.merge(Map.of(), "alice", "first", "reader");

    /** 并发创建账号，区分首次登记的 POST 冲突与已有 Secret 的 PUT 冲突。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void concurrentRegistrationPreservesTheOtherAccount(boolean first) throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            Secret initial = first ? null : secret("1", ALICE);
            Secret concurrent = secret("2", UsersSecret.merge(first ? Map.of() : ALICE, "bob", "second", "writer"));
            conflict(api, initial, concurrent, first ? "POST" : "PUT");
            UsersSecret.put(api.client, NS, INSTANCE, "carol", "third", "reader");

            Secret written = updated(api);
            assertThat(UsersSecret.passwords(written)).containsEntry("bob", "second").containsEntry("carol", "third");
            assertThat(UsersSecret.roles(written)).containsEntry("bob", "writer").containsEntry("carol", "reader");
            assertThat(written.getMetadata().getAnnotations()).containsEntry("retained", "yes");
        }
    }

    /** 改密遇到其他账号更新时只合并目标口令，不能带回旧角色或清除资源元数据。 */
    @Test
    void passwordRetryUsesFreshData() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            conflict(api, secret("1", ALICE), secret("2", UsersSecret.merge(ALICE, "bob", "second", "writer")), "PUT");
            Secret snapshot = UsersSecret.read(api.client, NS, INSTANCE);
            UsersSecret.putPassword(api.client, NS, INSTANCE, snapshot, "alice", "new");

            Secret written = updated(api);
            assertThat(UsersSecret.passwords(written)).containsExactlyInAnyOrderEntriesOf(Map.of("alice", "new", "bob", "second"));
            assertThat(UsersSecret.roles(written)).containsEntry("alice", "reader");
            assertThat(written.getMetadata().getAnnotations()).containsEntry("retained", "yes");
        }
    }

    /** 删除最后一个账号时另一个账号刚刚登记，旧版本的删除必须被拒绝，再只移除目标账号。 */
    @Test
    void lastRemovalDoesNotDeleteANewlyAddedAccount() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            conflict(api, secret("1", ALICE), secret("2", UsersSecret.merge(ALICE, "bob", "second", "writer")), "DELETE");
            Secret snapshot = UsersSecret.read(api.client, NS, INSTANCE);
            UsersSecret.remove(api.client, NS, INSTANCE, snapshot, "alice");

            String request = api.written("DELETE", PATH);
            assertThat(JsonMapper.builder().build().readTree(request).at("/preconditions/resourceVersion").asString())
                    .isEqualTo("1");
            assertThat(updated(api).getData()).containsOnlyKeys("bob", "role.bob");
        }
    }

    /** 正常清理最后一个账号也必须锁定读到的版本，不能按名称无条件删除。 */
    @Test
    void finalRemovalIncludesPreconditions() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(PATH, secret("1", ALICE));
            api.write("DELETE", PATH, 200, Map.of());
            Secret snapshot = UsersSecret.read(api.client, NS, INSTANCE);
            UsersSecret.remove(api.client, NS, INSTANCE, snapshot, "alice");
            String request = api.written("DELETE", PATH);
            assertThat(JsonMapper.builder().build().readTree(request).at("/preconditions/resourceVersion").asString())
                    .isEqualTo("1");
        }
    }

    /** 同账号变化或同名资源被替换时禁止把旧请求套在新凭据上。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changedTargetStopsRetries(boolean replaced) throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            Secret newer = secret("2", replaced ? ALICE : UsersSecret.merge(ALICE, "alice", "changed"));
            if (replaced) {
                newer.getMetadata().setUid("replacement");
            }
            conflict(api, secret("1", ALICE), newer, "PUT");
            Secret snapshot = UsersSecret.read(api.client, NS, INSTANCE);
            assertThatThrownBy(() -> UsersSecret.putPassword(api.client, NS, INSTANCE, snapshot, "alice", "new"))
                    .isInstanceOf(RuntimeException.class).hasMessageNotContaining("private-");
            assertThat(body(api).getMetadata().getResourceVersion()).isEqualTo("1");
        }
    }

    /** 竞争持续时必须停止，避免无限重试或退回无条件写入。 */
    @Test
    void conflictRetriesAreBounded() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(PATH, secret("1", ALICE));
            reject(api, "POST", COLLECTION);
            reject(api, "PUT", PATH);
            AtomicInteger attempts = new AtomicInteger();
            api.afterAttempt("PUT", PATH, attempts::incrementAndGet);
            Secret snapshot = UsersSecret.read(api.client, NS, INSTANCE);
            assertThatThrownBy(() -> UsersSecret.putPassword(api.client, NS, INSTANCE, snapshot, "alice", "new"))
                    .isInstanceOf(RuntimeException.class).hasMessageNotContaining("private-");
            assertThat(attempts.get()).isEqualTo(3);
        }
    }

    /** 普通拒绝不是版本冲突，保留原 HTTP 状态供执行面的异常处理器分类。 */
    @Test
    void forbiddenDeleteDoesNotRetryOrChangeTheRejection() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.get(PATH, secret("1", ALICE));
            api.write("DELETE", PATH, 403, new StatusBuilder().withCode(403).withReason("Forbidden").build());
            AtomicInteger attempts = new AtomicInteger();
            api.afterAttempt("DELETE", PATH, attempts::incrementAndGet);
            Secret snapshot = UsersSecret.read(api.client, NS, INSTANCE);
            assertThatThrownBy(() -> UsersSecret.remove(api.client, NS, INSTANCE, snapshot, "alice"))
                    .isInstanceOfSatisfying(KubernetesClientException.class, failure -> assertThat(failure.getCode()).isEqualTo(403));
            assertThat(attempts.get()).isOne();
            assertThat(api.written("PUT", PATH)).isNull();
        }
    }

    /** 第一位账号的登记必须走新建请求，保留后续账号归属判断需要的标签。 */
    @Test
    void firstAccountCreatesManagedSecret() throws IOException {
        try (KubernetesApiFixture api = new KubernetesApiFixture()) {
            api.post(COLLECTION, secret("1", ALICE));
            UsersSecret.put(api.client, NS, INSTANCE, "alice", "first", "reader");
            Secret written = new KubernetesSerialization().unmarshal(api.posted(COLLECTION), Secret.class);
            assertThat(written.getData()).isEqualTo(ALICE);
            assertThat(written.getMetadata().getLabels()).containsEntry("platform.coding/managed-by", "middleware");
            assertThat(api.written("PUT", PATH)).isNull();
        }
    }

    private static Secret secret(String version, Map<String, String> data) {
        return new SecretBuilder().withNewMetadata().withNamespace(NS).withName("orders-users")
                .withUid("shared").withResourceVersion(version).addToLabels("platform.coding/managed-by", "middleware")
                .addToAnnotations("retained", "yes").endMetadata().withData(data).build();
    }

    private static void conflict(KubernetesApiFixture api, Secret initial, Secret concurrent, String verb) {
        if (initial != null) {
            api.get(PATH, initial);
        }
        // 第一次读取返回原快照，后续读取均为竞争请求已经提交的版本。
        api.afterAttempt("GET", PATH, () -> api.get(PATH, concurrent));
        reject(api, "POST", COLLECTION);
        api.write("PUT", PATH, 200, concurrent);
        if (!"POST".equals(verb)) {
            reject(api, verb, PATH);
            api.afterAttempt(verb, PATH, () -> api.write("PUT", PATH, 200, concurrent));
        }
    }

    private static void reject(KubernetesApiFixture api, String verb, String path) {
        api.write(verb, path, 409, new StatusBuilder().withCode(409).withReason("Conflict")
                .withMessage("private-conflict").build());
    }

    private static Secret updated(KubernetesApiFixture api) {
        Secret written = body(api);
        assertThat(written.getMetadata().getResourceVersion()).isEqualTo("2");
        return written;
    }

    private static Secret body(KubernetesApiFixture api) {
        String request = api.written("PUT", PATH);
        assertThat(request).isNotNull();
        return new KubernetesSerialization().unmarshal(request, Secret.class);
    }
}
