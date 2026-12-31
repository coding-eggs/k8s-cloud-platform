package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 在确定的集群调用边界和真实轮询休眠期间发出中断，核对后续请求及中断标记。 */
@Timeout(15)
class KafkaUserInterruptionTest {
    private final KafkaUserAdapter adapter = new KafkaUserAdapter();
    private final MiddlewareUserRef ref = new MiddlewareUserRef("orders", "demo", "instance");
    private final KubernetesClient client = mock();
    private final Resource<GenericKubernetesResource> kafka = mock();
    private final Resource<GenericKubernetesResource> user = mock(RETURNS_SELF);
    private final Resource<GenericKubernetesResource> createUser = mock(RETURNS_SELF);
    private final Resource<Secret> credential = mock();
    private final Resource<Secret> platform = mock();
    private final Resource<Secret> save = mock(RETURNS_SELF);
    private final GenericKubernetesResource live = KafkaUserAdapter.userCr("alice", "orders");

    @BeforeEach
    void cluster() {
        MixedOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                clusters = mock(), accounts = mock();
        NonNamespaceOperation<GenericKubernetesResource, GenericKubernetesResourceList, Resource<GenericKubernetesResource>>
                instances = mock(), users = mock();
        when(client.genericKubernetesResources(KafkaMiddlewareAdapter.KAFKA)).thenReturn(clusters);
        when(clusters.inNamespace("demo")).thenReturn(instances);
        when(instances.withName("orders")).thenReturn(kafka);
        GenericKubernetesResource instance = new GenericKubernetesResource();
        instance.setAdditionalProperty("spec", Map.of("kafka", Map.of("listeners", KafkaMiddlewareAdapter.listeners())));
        instance.setMetadata(KafkaUserAdapter.userCr("orders", "orders").getMetadata());
        instance.getMetadata().setUid("cluster-1");
        live.getMetadata().setUid("old-1");
        live.getMetadata().setResourceVersion("user-version");
        when(kafka.get()).thenReturn(instance);
        when(client.genericKubernetesResources(KafkaUserAdapter.USER_CRD)).thenReturn(accounts);
        when(accounts.inNamespace("demo")).thenReturn(users);
        when(users.withName("alice")).thenReturn(user);
        when(users.resource(any(GenericKubernetesResource.class))).thenReturn(createUser);

        MixedOperation<Secret, SecretList, Resource<Secret>> secrets = mock();
        NonNamespaceOperation<Secret, SecretList, Resource<Secret>> namespace = mock();
        when(client.secrets()).thenReturn(secrets);
        when(secrets.inNamespace("demo")).thenReturn(namespace);
        when(namespace.withName("alice")).thenReturn(credential);
        when(namespace.withName("orders-users")).thenReturn(platform);
        when(namespace.resource(any(Secret.class))).thenReturn(save);
        Secret stored = new SecretBuilder().withNewMetadata().withResourceVersion("1")
                .addToLabels("platform.coding/managed-by", "middleware").endMetadata().build();
        when(save.update()).thenReturn(stored);
        when(save.create()).thenReturn(stored);
        when(platform.get()).thenReturn(stored);
        GenericKubernetesResource submitted = KafkaUserAdapter.userCr("alice", "orders");
        submitted.getMetadata().setUid("new-1");
        when(createUser.create()).thenReturn(submitted);
    }

    private void registerOldUser() {
        when(platform.get()).thenReturn(new SecretBuilder().withNewMetadata().withResourceVersion("1")
                .addToLabels("platform.coding/managed-by", "middleware").endMetadata().addToData("alice", "b2xk").build());
    }

    /** 已取消的创建和重置不再向集群提交新请求。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void alreadyInterruptedTaskDoesNotStart(boolean reset) {
        Thread.currentThread().interrupt();
        assertCancelled(reset, reset ? "重置" : "创建");
        verifyNoInteractions(kafka, user, credential, createUser, platform);
    }

    @Test
    void interruptedAfterCheckingNameCannotCreate() {
        when(credential.get()).thenAnswer(call -> interruptAndReturn(null));
        assertCancelled(false, "创建");
        verifyNoInteractions(createUser);
    }

    @Test
    void interruptedDuringOwnershipCheckCannotDelete() {
        when(user.get()).thenAnswer(call -> interruptAndReturn(live));
        assertCancelled(true, "删除");
        verify(user, never()).delete();
        verifyNoInteractions(createUser);
    }

    @Test
    void interruptedAfterUserDisappearsDoesNotQueryTheOldSecret() {
        when(user.get()).thenReturn(live).thenAnswer(call -> interruptAndReturn(null));
        assertCancelled(true, "删除");
        verify(user).delete();
        verifyNoInteractions(credential, createUser);
    }

    @Test
    void interruptedAfterOldSecretDisappearsDoesNotRecreate() {
        when(user.get()).thenReturn(live).thenReturn(null);
        when(credential.get()).thenAnswer(call -> interruptAndReturn(null));
        assertCancelled(true, "重建");
        verify(user).delete();
        verifyNoInteractions(createUser);
    }

    /** 即使读取返回了有效口令，同一调用发出的取消信号也不能被当作成功。 */
    @Test
    void interruptedCredentialReadDoesNotReturnThePassword() {
        Secret generated = new SecretBuilder().withNewMetadata().addToLabels("strimzi.io/cluster", "orders")
                .endMetadata().addToData("password", "YWJjZA==").build();
        when(credential.get()).thenReturn(null).thenAnswer(call -> interruptAndReturn(generated));
        assertCancelled(false, "创建");
        verify(createUser).create();
        verify(credential, times(2)).get();
    }

    /** 创建和重建都已提交写请求，休眠中断后不应再查询凭据或补偿删除。 */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void interruptWhileAwaitingNewCredentialStopsPolling(boolean reset) throws Exception {
        CountDownLatch polled = new CountDownLatch(1);
        if (reset) {
            when(user.get()).thenReturn(live).thenReturn(null);
        }
        when(credential.get()).thenReturn(null).thenAnswer(call -> {
            polled.countDown();
            return null;
        });
        interruptSleepingWorker(polled, reset, reset ? "重建" : "创建");
        verify(createUser).create();
        verify(credential, times(2)).get();
        verify(user, times(reset ? 1 : 0)).delete();
    }

    /** 删除请求已提交，用户仍存在。中断后不能继续跑完剩余轮次或重建。 */
    @Test
    void interruptWhileAwaitingDeletionStopsBeforeRecreation() throws Exception {
        CountDownLatch polled = new CountDownLatch(1);
        when(user.get()).thenReturn(live).thenAnswer(call -> {
            polled.countDown();
            return live;
        });
        interruptSleepingWorker(polled, true, "删除");
        verify(user).delete();
        verify(user, times(2)).get();
        verifyNoInteractions(credential, createUser);
    }

    private static <T> T interruptAndReturn(T value) {
        Thread.currentThread().interrupt();
        return value;
    }

    private void assertCancelled(boolean reset, String stage) {
        Throwable failure;
        boolean interrupted;
        if (reset && !Thread.currentThread().isInterrupted()) {
            registerOldUser();
        }
        try {
            failure = catchThrowable(() -> {
                if (reset) {
                    adapter.changePassword(client, ref, "alice", "unused");
                } else {
                    adapter.create(client, ref, "alice", "unused", "client");
                }
            });
        } finally {
            // 记录并清除本次测试的标记，避免污染 JUnit 复用的线程。
            interrupted = Thread.interrupted();
        }
        assertThat(interrupted).isTrue();
        assertThat(failure).isInstanceOfSatisfying(CloudPlatformException.class, error -> {
            assertThat(error.getCode()).isEqualTo(EnumResponseType.ERROR.getCode());
            assertThat(error.getMsg()).contains(stage, "中断").doesNotContain("超时", "unused");
        });
    }

    private void interruptSleepingWorker(CountDownLatch polled, boolean reset, String stage) throws Exception {
        FutureTask<Void> task = new FutureTask<>(() -> {
            assertCancelled(reset, stage);
            return null;
        });
        Thread worker = Thread.ofVirtual().start(task);
        try {
            // 先确认首次轮询已发生，再等线程进入定时休眠，避免靠固定延时猜测执行阶段。
            assertThat(polled.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (worker.getState() != Thread.State.TIMED_WAITING && !task.isDone() && System.nanoTime() < deadline) {
                Thread.sleep(1);
            }
            assertThat(worker.getState()).isEqualTo(Thread.State.TIMED_WAITING);
            worker.interrupt();
            task.get(3, TimeUnit.SECONDS);
        } finally {
            worker.interrupt();
            worker.join(3000);
        }
    }
}
