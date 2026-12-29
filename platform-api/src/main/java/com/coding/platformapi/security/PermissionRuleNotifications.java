package com.coding.platformapi.security;

import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.components.permission.PlatformServices;
import com.coding.common.exception.FailureDiagnostics;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.UUID;

/** 以 Redis 广播重读信号，权限内容始终由各实例从数据库加载。 */
@Slf4j
@Configuration(proxyBeanMethods = false)
@RequiredArgsConstructor
public class PermissionRuleNotifications {

    // API 单独订阅，避免 API 自己被计入原频道的网关订阅者数量。
    static final String API_CHANNEL = PermissionRegistry.RELOAD_CHANNEL + ":" + PlatformServices.API;
    private static final Duration RETRY_DELAY = Duration.ofSeconds(2);

    private final StringRedisTemplate redis;
    private final String instanceId = UUID.randomUUID().toString();

    /** 两个频道独立投递。订阅者数量只表示 Redis 的投递结果，不能确认各实例已完成重载。 */
    public boolean publish() {
        // 保留网关原有频道和消息内容。
        boolean gatewayNotified = send(PermissionRegistry.RELOAD_CHANNEL, "reload");
        // 即使网关通知失败，也要让其他 API 实例尽快重读。发送方用实例标识过滤自身回声。
        boolean apiNotified = send(API_CHANNEL, instanceId);
        return gatewayNotified && apiNotified;
    }

    private boolean send(String channel, String message) {
        try {
            Long listeners = redis.convertAndSend(channel, message);
            if (listeners != null && listeners > 0) {
                return true;
            }
            log.warn("[RBAC] 权限刷新频道未确认有订阅者，等待定时刷新 channel={}", channel);
        } catch (RuntimeException failure) {
            log.error("[RBAC] 权限刷新通知发送失败，等待定时刷新 channel={}", channel,
                    FailureDiagnostics.diagnostic(failure));
        }
        return false;
    }

    /** Redis 不可用时独立重连，不阻断 API 启动或定时刷新。容器关闭时取消订阅。 */
    @Bean(destroyMethod = "dispose")
    Disposable permissionRuleSubscription(ReactiveStringRedisTemplate subscriber, PermissionRuleReloader reloader) {
        // 每次重连重新建立订阅，异常断线退避重试，正常结束也延迟重订。
        return Flux.defer(() -> subscriber.listenToChannel(API_CHANNEL))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, RETRY_DELAY).maxBackoff(Duration.ofMinutes(1))
                        .doBeforeRetry(signal -> log.error("[RBAC] API 权限规则订阅失败，将重新订阅",
                                FailureDiagnostics.diagnostic(signal.failure()))))
                .repeatWhen(done -> done.delayElements(RETRY_DELAY))
                // 先过滤自身回声，再合并积压的重读请求，避免覆盖其他实例的通知。
                .filter(message -> !instanceId.equals(message.getMessage()))
                .onBackpressureLatest()
                // 在工作线程上执行阻塞式数据库查询，收到通知只更新本地，不再转发。
                .publishOn(Schedulers.boundedElastic(), 1)
                .subscribe(message -> reloader.tryReload());
    }
}
