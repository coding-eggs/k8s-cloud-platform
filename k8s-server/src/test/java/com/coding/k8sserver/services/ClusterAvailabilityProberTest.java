package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.data.mapper.auth.PlatformTenantMapper;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 定时任务只是调用者：探活与状态回写都在 {@link KubernetesClientFactory#probeAllClusters()} 里。 */
class ClusterAvailabilityProberTest {

    /** 为探测任务的调度测试启用定时执行。 */
    @EnableScheduling
    static class Scheduling {}

    @Test
    void 首轮探活在后台立即执行且阻塞时应用仍能完成启动() throws Exception {
        K8sClusterMapper store = mock(K8sClusterMapper.class);
        Thread startup = Thread.currentThread();
        CompletableFuture<Thread> started = new CompletableFuture<Thread>();
        CountDownLatch release = new CountDownLatch(1);
        when(store.listAll()).thenAnswer(call -> {
            started.complete(Thread.currentThread());
            if (Thread.currentThread() != startup) {
                release.await(10, TimeUnit.SECONDS);
            }
            return List.of();
        });

        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(K8sClusterMapper.class, () -> store);
            context.registerBean(PlatformTenantMapper.class, () -> mock(PlatformTenantMapper.class));
            context.registerBean(PlatformTenantNamespaceMapper.class, () -> mock(PlatformTenantNamespaceMapper.class));
            context.registerBean(PlatformRbacTemplateMapper.class, () -> mock(PlatformRbacTemplateMapper.class));
            context.register(Scheduling.class, KubernetesClientFactory.class, ClusterAvailabilityProber.class);
            try {
                context.refresh();
                assertThat(started.get(5, TimeUnit.SECONDS)).isNotSameAs(startup);
                verify(store).listAll();
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void 定时任务委托给工厂探活() {
        KubernetesClientFactory clientFactory = mock(KubernetesClientFactory.class);

        new ClusterAvailabilityProber(clientFactory).probeAll();

        verify(clientFactory).probeAllClusters();
    }
}
