package com.coding.gateway.security;

import org.springframework.data.redis.connection.ReactiveRedisConnectionFactory;
import org.springframework.data.redis.core.ReactiveStringRedisTemplate;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import reactor.util.retry.Retry;
import java.time.Duration;
import lombok.extern.slf4j.Slf4j;
import com.coding.common.components.permission.PermissionRegistry;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.auth.PlatformPermissionMapper;
import com.coding.gateway.route.PlatformRouteProperties;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** 将权限注册表和重载任务注册到网关上下文。 */
@Configuration(proxyBeanMethods = false)
@Slf4j
@MapperScan({"com.coding.data.mapper.auth", "com.coding.data.mapper.system"})
public class PermissionTableConfig {

    // Subscribe asynchronously so Redis outages do not prevent startup or periodic reloads.
    @Bean(destroyMethod = "dispose")
    Disposable permissionRuleSubscription(ReactiveRedisConnectionFactory factory, PermissionRegistryReloader loader) {
        ReactiveStringRedisTemplate redis = new ReactiveStringRedisTemplate(factory);
        return Flux.defer(() -> redis.listenToChannel(PermissionRegistry.RELOAD_CHANNEL))
                .retryWhen(Retry.backoff(Long.MAX_VALUE, Duration.ofSeconds(2)).maxBackoff(Duration.ofMinutes(1))
                        .doBeforeRetry(signal -> log.error("权限规则订阅失败，保留定时刷新并重试",
                                FailureDiagnostics.diagnostic(signal.failure()))))
                .repeatWhen(done -> done.delayElements(Duration.ofSeconds(2)))
                .onBackpressureLatest()
                .publishOn(Schedulers.boundedElastic(), 1)
                .subscribe(message -> {
                    log.info("收到接口权限刷新通知");
                    loader.reload();
                });
    }

    /** 创建端点与权限码的映射表。 */
    @Bean
    public PermissionRegistry permissionRegistry() {
        return new PermissionRegistry(List.of()); // 由 PermissionRegistryReloader 启动时填满
    }

    /** 注册权限表重载任务。 */
    @Bean
    public PermissionRegistryReloader permissionRegistryReloader(PlatformPermissionMapper mapper,
                                                                 PermissionRegistry registry,
                                                                 PlatformRouteProperties props) {
        Set<String> routed = props.routes().stream().map(PlatformRouteProperties.Route::service).collect(Collectors.toSet());
        return new PermissionRegistryReloader(mapper, registry, props.permissionReloadInterval(), routed);
    }
}
