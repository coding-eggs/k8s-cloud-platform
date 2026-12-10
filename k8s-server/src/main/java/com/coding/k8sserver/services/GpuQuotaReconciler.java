package com.coding.k8sserver.services;

import com.coding.data.mapper.k8s.GpuQuotaMapper;
import java.util.concurrent.atomic.AtomicBoolean;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@RequiredArgsConstructor
@Slf4j
class GpuQuotaReconciler {
    private final GpuQuotaMapper mapper;
    private final GpuQuotaLedger ledger;
    private final AtomicBoolean running = new AtomicBoolean();

    @Scheduled(fixedDelayString="${platform.gpu.quota.reconcile-ms:60000}", initialDelayString="${platform.gpu.quota.initial-delay-ms:30000}")
    public void schedule() {
        if (!running.compareAndSet(false,true)) return;
        Thread.startVirtualThread(() -> {
            try {
                for (var scope : mapper.scopes()) {
                    try {
                        ledger.reconcile(scope.getClusterId(),scope.getNamespaceName(),scope.getNamespaceUid());
                    } catch (RuntimeException e) {
                        log.warn("GPU 配额未能对账：{}/{}",scope.getClusterId(),scope.getNamespaceName(),e);
                    }
                }
            } catch (RuntimeException e) {
                log.warn("GPU 配额扫描失败",e);
            } finally {
                running.set(false);
            }
        });
    }
}
