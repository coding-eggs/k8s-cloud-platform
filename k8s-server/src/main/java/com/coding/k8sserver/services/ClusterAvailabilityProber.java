package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import lombok.RequiredArgsConstructor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 由 Spring 调度器立即执行首轮探活，避免集群连接超时阻塞服务启动。
 * 每轮完成后再等待配置的间隔，同一副本内不会并发探测两轮。
 */
@Component
@RequiredArgsConstructor
public class ClusterAvailabilityProber {

    private final KubernetesClientFactory clientFactory;

    /** 逐集群探测可访问状态。 */
    @Scheduled(initialDelay = 0, fixedDelayString = "${platform.cluster.probe.interval:2m}")
    public void probeAll() {
        clientFactory.probeAllClusters();
    }
}
