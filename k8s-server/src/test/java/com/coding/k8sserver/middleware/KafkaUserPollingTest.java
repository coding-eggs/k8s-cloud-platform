package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareUserCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCredentialDTO;
import com.coding.common.models.middleware.MiddlewareUserPasswordRequestDTO;
import com.coding.k8sserver.KubernetesApiFixture;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClientException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.coding.k8sserver.middleware.KafkaAccountFixture.CREDENTIAL;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.GENERATED;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.PLATFORM;
import static com.coding.k8sserver.middleware.KafkaAccountFixture.USER;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

/** 经账号服务、真实 Kafka 适配器和本机模拟的 Kubernetes 接口验证平台最终登记的凭据。 */
@Timeout(30)
class KafkaUserPollingTest {
    private static final String REQUEST = "r20-request-marker";

    /** 首次读到空值或解码后仅含空白时，创建和重置都必须等待 Operator 真正下发口令。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void blankPasswordNeverSubstitutesTheRequestedPassword(boolean reset) throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(reset)) {
            KubernetesApiFixture api = f.api;
            MiddlewareUserService service = f.service();
            f.onCreate = () -> {
                f.provision(reset ? " \t " : "");
                api.afterAttempt("GET", CREDENTIAL, () -> f.provision(GENERATED));
            };

            MiddlewareUserCredentialDTO result = operate(service, reset);
            Secret stored = f.platform;
            assertThat(stored.getMetadata().getName()).isEqualTo("orders-users");
            assertThat(UsersSecret.passwords(stored).get("alice").equals(REQUEST))
                    .as("平台不得保存请求口令").isFalse();
            assertThat(UsersSecret.passwords(stored).get("alice").equals(GENERATED)).isTrue();
            assertThat(result.getPassword().equals(GENERATED)).isTrue();
        }
    }

    /** 让 HTTP 请求停在服务端响应之前，验证 Fabric8 包装中断时也能识别实际等待阶段。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptionDuringHttpReadStopsAtTheSubmittedOperation(boolean reset) throws Exception {
        try (KafkaAccountFixture f = new KafkaAccountFixture(reset)) {
            KubernetesApiFixture api = f.api;
            MiddlewareUserService service = f.service();
            CountDownLatch reading = new CountDownLatch(1);
            CountDownLatch release = new CountDownLatch(1);
            if (reset) {
                f.onDelete = () -> api.afterAttempt("GET", USER, () -> holdResponse(reading, release));
            } else {
                f.onCreate = () -> api.afterAttempt("GET", CREDENTIAL, () -> holdResponse(reading, release));
            }
            FutureTask<Throwable> task = new FutureTask<>(() -> {
                Throwable failure = catchThrowable(() -> operate(service, reset));
                assertThat(Thread.currentThread().isInterrupted()).isTrue();
                return failure;
            });
            Thread worker = Thread.ofVirtual().start(task);
            try {
                assertThat(reading.await(5, TimeUnit.SECONDS)).isTrue();
                worker.interrupt();
                Throwable error = task.get(5, TimeUnit.SECONDS);
                assertThat(error).isInstanceOf(CloudPlatformException.class)
                        .hasMessageContaining("中断").hasMessageContaining(reset ? "删除" : "创建")
                        .hasMessageNotContaining(REQUEST).hasMessageNotContaining("127.0.0.1");
                assertThat(f.creates.get()).isEqualTo(reset ? 0 : 1);
                assertThat(f.deletes.get()).isEqualTo(reset ? 1 : 0);
                // 操作意图已登记，账号口令不能提前更改。
                assertThat(UsersSecret.passwords(f.platform).get("alice")).isEqualTo(reset ? "old" : null);
                assertThat(api.written("DELETE", PLATFORM)).isNull();
            } finally {
                release.countDown();
                worker.interrupt();
                worker.join(3000);
            }
            // 请求结束后模拟集群完成删除或下发口令，重试只继续未完成的步骤。
            if (reset) {
                f.removeOld();
            } else {
                f.provision(GENERATED);
            }
            assertThat(operate(f.service(), reset).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.creates.get()).isOne();
            assertThat(f.deletes.get()).isEqualTo(reset ? 1 : 0);
        }
    }

    private static void holdResponse(CountDownLatch reading, CountDownLatch release) {
        reading.countDown();
        try {
            release.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 没有中断信号时，集群拒绝读取凭据仍按原来的 Kubernetes 异常处理。 */
    @Test
    void ordinaryForbiddenResponseKeepsItsStatus() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            KubernetesApiFixture api = f.api;
            MiddlewareUserService service = f.service();
            f.onCreate = () -> api.forbid(CREDENTIAL);
            assertThatThrownBy(() -> operate(service, false))
                    .isInstanceOfSatisfying(KubernetesClientException.class,
                            failure -> assertThat(failure.getCode()).isEqualTo(403));
            assertThat(UsersSecret.passwords(f.platform)).isEmpty();
        }
    }

    /** 空白口令持续到轮询结束时保留正常超时语义，不登记任何请求口令。 */
    @Test
    void persistentBlankCredentialTimesOutWithoutRegisteringPassword() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(false)) {
            KubernetesApiFixture api = f.api;
            MiddlewareUserService service = f.service();
            AtomicInteger reads = new AtomicInteger();
            f.onCreate = () -> {
                f.provision("  ");
                countReads(api, CREDENTIAL, reads);
            };

            assertThatThrownBy(() -> operate(service, false))
                    .isInstanceOfSatisfying(CloudPlatformException.class,
                            error -> assertThat(error.getCode()).isEqualTo(EnumResponseType.ERROR.getCode()))
                    .hasMessageContaining("超时").hasMessageContaining("凭据")
                    .hasMessageNotContaining("中断").hasMessageNotContaining(REQUEST);
            assertThat(reads.get()).isEqualTo(10);
            assertThat(UsersSecret.passwords(f.platform)).isEmpty();
            assertThat(api.written("DELETE", USER)).isNull();
            f.provision(GENERATED);
            assertThat(operate(f.service(), false).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.creates.get()).isOne();
        }
    }

    /** KafkaUser 已删除但同名 Secret 未消失时，禁止提前重建、同步或清理平台凭据。 */
    @Test
    void oldSecretTimeoutNeverRecreatesOrAltersThePlatformCredential() throws IOException {
        try (KafkaAccountFixture f = new KafkaAccountFixture(true)) {
            KubernetesApiFixture api = f.api;
            MiddlewareUserService service = f.service();
            AtomicInteger reads = new AtomicInteger();
            f.onDelete = () -> {
                api.absent(USER);
                countReads(api, CREDENTIAL, reads);
            };
            assertThatThrownBy(() -> operate(service, true))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("超时")
                    .hasMessageContaining("尚未删除").hasMessageNotContaining("中断");
            assertThat(reads.get()).isEqualTo(10);
            assertThat(f.creates.get()).isZero();
            assertThat(UsersSecret.passwords(f.platform)).containsEntry("alice", "old");
            assertThat(api.written("DELETE", PLATFORM)).isNull();
            f.removeOld();
            assertThat(operate(f.service(), true).getPassword().equals(GENERATED)).isTrue();
            assertThat(f.deletes.get()).isOne();
        }
    }

    /** 模拟服务每次 GET 只消费一个回调，重新登记以统计下一次查询。 */
    private static void countReads(KubernetesApiFixture api, String path, AtomicInteger reads) {
        api.afterAttempt("GET", path, () -> {
            reads.incrementAndGet();
            countReads(api, path, reads);
        });
    }

    static MiddlewareUserCredentialDTO operate(MiddlewareUserService service, boolean reset) {
        if (reset) {
            MiddlewareUserPasswordRequestDTO req = new MiddlewareUserPasswordRequestDTO();
            req.setTenantId("tenant");
            req.setClusterId("c");
            req.setNamespace("demo");
            req.setName("orders");
            req.setInstanceId("instance");
            req.setUsername("alice");
            req.setNewPassword(REQUEST);
            return service.changePassword("kafka", req);
        }
        MiddlewareUserCreateRequestDTO req = new MiddlewareUserCreateRequestDTO();
        req.setTenantId("tenant");
        req.setClusterId("c");
        req.setNamespace("demo");
        req.setName("orders");
        req.setInstanceId("instance");
        req.setUsername("alice");
        req.setRole("client");
        req.setPassword(REQUEST);
        return service.create("kafka", req);
    }
}
