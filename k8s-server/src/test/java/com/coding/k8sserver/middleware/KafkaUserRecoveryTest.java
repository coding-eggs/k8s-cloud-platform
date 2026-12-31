package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.middleware.MiddlewareUserCredentialDTO;
import com.coding.common.models.middleware.MiddlewareUserView;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.Map;

import static com.coding.k8sserver.middleware.KafkaAccountFixture.CREDENTIAL;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.GENERATED;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.INSTANCE;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.PLATFORM;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.USER;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.USERS;
import static com.coding.k8sserver.middleware.KafkaUserPollingTest.operate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 每次请求重新构造账号服务，恢复只能依赖集群中的操作记录和当前资源。 */
@Timeout(30)
class KafkaUserRecoveryTest {
    /** 远端已经创建，但服务未能读取凭据。再次操作只能补登记，不能删掉已经生效的新账号。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void resumeSubmittedUserWithoutRecreatingOrRotatingAgain(boolean reset) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(reset)) {
            stopAfterCreate(f, reset);
            f.provision(GENERATED);
            MiddlewareUserCredentialDTO value = operate(f.service(), reset);
            assertThat(value.getPassword().equals(GENERATED)).isTrue();
            assertThat(UsersSecret.passwords(f.platform).get("alice").equals(GENERATED)).isTrue();
            assertThat(UsersSecret.roles(f.platform)).containsEntry("alice", "client");
            assertThat(f.creates.get()).isOne();
            assertThat(f.deletes.get()).isEqualTo(reset ? 1 : 0);
            assertThat(f.api.written("PATCH", USER)).isNull();
            assertThat(f.api.written("PUT", PLATFORM)).contains("resourceVersion");
            assertThat(f.platform.getMetadata().getAnnotations().toString())
                    .doesNotContain("r20-request-marker", GENERATED);
            // 登记完成后再次新增必须拒绝，不能借创建接口重复取回已有口令。
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.creates.get()).isOne();
        }
    }

    /** 旧用户已删除时页面仍能发起改密，恢复前仍要等同名 Secret 消失。 */
    @Test
    void resumeDeletedAccountFromListWithoutDeletingAgain() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            f.onDelete = () -> {
                f.removeOld();
                f.api.forbid(CREDENTIAL);
            };
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(KubernetesClientException.class);
            KafkaUserAdapter adapter = new KafkaUserAdapter();
            assertThat(adapter.list(f.api.client, INSTANCE)).extracting(MiddlewareUserView::getUsername)
                    .containsExactly("alice");
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            f.api.absent(CREDENTIAL);
            assertThat(operate(f.service(), true).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.creates.get()).isOne();
            assertThat(f.deletes.get()).isOne();
            assertThat(f.api.written("DELETE", USER)).contains("resourceVersion", "user-version");
            assertThat(UsersSecret.passwords(f.platform)).containsEntry("bob", "b");
        }
    }

    @Test
    void failureToRecordOperationStopsBeforeDeletion() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            f.api.write("PUT", PLATFORM, 409, Map.of("code", 409));
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.deletes.get()).isZero();
            assertThat(f.creates.get()).isZero();
        }
    }

    /** 等到凭据就绪时模拟另一个请求抢先更新平台 Secret，禁止无版本覆盖。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedCredentialCommitCanBeRetriedWithoutRepeatingMutation(boolean reset) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(reset)) {
            f.onCreate = () -> {
                f.provision(GENERATED);
                f.api.afterAttempt("GET", CREDENTIAL, () -> f.api.write("PUT", PLATFORM, 409, Map.of("code", 409)));
            };
            assertThatThrownBy(() -> operate(f.service(), reset)).isInstanceOf(CloudPlatformException.class)
                    .hasMessageNotContaining(GENERATED).hasMessageNotContaining("r20-request-marker");
            f.api.write("PUT", PLATFORM, 200, Map.of("metadata", Map.of("resourceVersion", "100")));
            assertThat(operate(f.service(), reset).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.creates.get()).isOne();
            assertThat(f.deletes.get()).isEqualTo(reset ? 1 : 0);
        }
    }

    /** 无恢复凭证时，仅有同名资源、集群标签、旧平台记录中的任一项都不能授权接管。 */
    @Test
    void noImplicitClaimOrRecreationFromAnOrphanedRegistration() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            f.setUser(KafkaUserAdapter.userCr("alice", "orders"), "manual");
            f.provision("manual");
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.platform).isNull();
            assertThat(f.deletes.get()).isZero();
        }
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            f.removeOld();
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(CloudPlatformException.class);
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.creates.get()).isZero();
        }
    }

    /** 已提交的操作不能跟随同名资源跨实例、跨 UID，或采信其他用户的 Secret。 */
    @ParameterizedTest
    @ValueSource(strings = {"cluster", "instance", "user", "manual", "secret", "registration", "delete"})
    void changedOwnershipStopsRecovery(String changed) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            stopAfterCreate(f, true);
            f.provision(GENERATED);
            KafkaUserAdapter adapter = new KafkaUserAdapter();
            MiddlewareUserRef ref = "instance".equals(changed)
                    ? new MiddlewareUserRef("orders", "demo", "other") : INSTANCE;
            switch (changed) {
                case "cluster" -> f.cluster("cluster-2");
                case "user" -> f.setUser(f.user, "replacement");
                case "manual" -> f.setUser(KafkaUserAdapter.userCr("alice", "orders"), "new-1");
                case "secret" -> f.api.get(CREDENTIAL, KafkaAccountFixture.credential("other", "old-1"));
                case "registration" -> f.setPlatform(new SecretBuilder(f.platform).removeFromData("alice").build());
                default -> { }
            }
            assertThatThrownBy(() -> {
                if ("delete".equals(changed)) {
                    adapter.drop(f.api.client, ref, "alice");
                } else {
                    adapter.changePassword(f.api.client, ref, "alice", "unused");
                }
            }).isInstanceOf(CloudPlatformException.class);
            assertThat(f.deletes.get()).isOne();
            assertThat(f.creates.get()).isOne();
            assertThat(UsersSecret.passwords(f.platform).get("alice")).isNotEqualTo(GENERATED);
        }
    }

    /** 创建时检查通过后出现同名用户，API Server 返回冲突，不能再改用覆盖写。 */
    @Test
    void createConflictCannotReplaceAnAccount() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            f.api.write("POST", USERS, 409, Map.of("code", 409));
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.api.written("PATCH", USER)).isNull();
            assertThat(f.creates.get()).isZero();
            assertThat(UsersSecret.passwords(f.platform)).isEmpty();
        }
    }

    /** 已创建用户，但记录新 UID 的更新失败。只有本次提交的标识可以关联到待恢复记录。 */
    @Test
    void resumeWhenBindingUidFailed() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            f.onCreate = () -> {
                f.provision(GENERATED);
                f.api.write("PUT", PLATFORM, 409, Map.of("code", 409));
            };
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            f.api.write("PUT", PLATFORM, 200, Map.of("metadata", Map.of("resourceVersion", "3")));
            assertThat(operate(f.service(), false).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.creates.get()).isOne();
        }
    }

    /** 无属主引用时，必须能从具备相同操作标识的凭据模板确认来源。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void credentialWithoutOwnerRequiresMatchingTemplate(boolean matches) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            stopAfterCreate(f, false);
            Map<String, String> marker = f.user.getMetadata().getAnnotations();
            assertThat(f.api.posted(USERS)).contains("template", "secret", "annotations");
            f.api.get(CREDENTIAL, new SecretBuilder(KafkaAccountFixture.credential(GENERATED, "new-1"))
                    .editMetadata().withOwnerReferences().withAnnotations(matches ? marker : Map.of())
                    .endMetadata().build());
            if (matches) {
                assertThat(operate(f.service(), false).getPassword().equals(GENERATED)).isTrue();
            } else {
                assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
                assertThat(UsersSecret.passwords(f.platform)).isEmpty();
            }
        }
    }

    /** 删除正在收尾时，重试只等待同一旧资源被回收，不再发第二次 DELETE。 */
    @Test
    void deletionAlreadyAcceptedIsNotResubmitted() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            f.onDelete = () -> f.api.forbid(USER);
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(KubernetesClientException.class);
            f.user.getMetadata().setDeletionTimestamp("2026-01-01T00:00:00Z");
            f.setUser(f.user, "old-1");
            f.api.afterAttempt("GET", USER, f::removeOld);
            assertThat(operate(f.service(), true).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.deletes.get()).isOne();
            assertThat(f.creates.get()).isOne();
        }
    }

    /** 在读取实际凭据时替换 Kafka 或用户，登记前必须再核对一次归属。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void changedWhileWaitingCannotBeCommitted(boolean cluster) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            f.onCreate = () -> {
                f.provision(GENERATED);
                f.api.afterAttempt("GET", CREDENTIAL, () -> {
                    if (cluster) {
                        f.cluster("replaced");
                    } else {
                        f.setUser(f.user, "replaced");
                    }
                });
            };
            assertThatThrownBy(() -> operate(f.service(), false)).isInstanceOf(CloudPlatformException.class);
            assertThat(UsersSecret.passwords(f.platform)).isEmpty();
        }
    }

    /** 删除正式登记账号时须保留还没有口令的其他账号记录，不能移除整个凭据 Secret。 */
    @Test
    void deletingLastRegisteredUserPreservesAnotherPendingAccount() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            operate(f.service(), false);
            f.setPlatform(new SecretBuilder(f.platform).editMetadata()
                    .addToAnnotations("platform.coding/kafka-user-other", "pending").endMetadata().build());
            new KafkaUserAdapter().drop(f.api.client, INSTANCE, "alice");
            assertThat(UsersSecret.passwords(f.platform)).isEmpty();
            assertThat(UsersSecret.roles(f.platform)).isEmpty();
            assertThat(f.platform.getMetadata().getAnnotations()).containsOnlyKeys("platform.coding/kafka-user-other");
            assertThat(f.api.written("DELETE", PLATFORM)).isNull();
        }
    }

    @Test
    void replacedClusterBetweenDeleteAndRebuildCannotReceiveUser() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            f.onDelete = () -> {
                f.removeOld();
                f.cluster("replaced");
            };
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.creates.get()).isZero();
            assertThat(f.deletes.get()).isOne();
            assertThat(UsersSecret.passwords(f.platform)).containsEntry("alice", "old");
        }
    }

    /** 同一实例名在登记意图后被复用时，不允许再向新实例提交删除。 */
    @Test
    void clusterChangedWhenSavingIntentCannotReceiveDeletion() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            f.onSave = () -> f.cluster("replaced");
            assertThatThrownBy(() -> operate(f.service(), true)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.deletes.get()).isZero();
        }
    }

    /** 同名的手工 Secret 不具备平台管理标签，不能用它登记或恢复账号。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unrelatedPlatformSecretCannotAuthorizeAnOperation(boolean reset) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(reset)) {
            SecretBuilder foreign = new SecretBuilder().withNewMetadata().withName("orders-users")
                    .withResourceVersion("1").endMetadata();
            if (reset) {
                foreign.addToData("alice", "b2xk");
            }
            f.setPlatform(foreign.build());
            assertThatThrownBy(() -> operate(f.service(), reset)).isInstanceOf(CloudPlatformException.class);
            assertThat(f.creates.get()).isZero();
            assertThat(f.deletes.get()).isZero();
            assertThat(f.api.written("PUT", PLATFORM)).isNull();
        }
    }

    private static void stopAfterCreate(KafkaAccountFixture f, boolean reset) {
        f.onCreate = () -> f.api.forbid(CREDENTIAL);
        assertThatThrownBy(() -> operate(f.service(), reset)).isInstanceOf(KubernetesClientException.class);
    }
}
