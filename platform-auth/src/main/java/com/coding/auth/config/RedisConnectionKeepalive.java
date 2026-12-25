package com.coding.auth.config;

import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 定期向 Redis 发送 PING，减少共享连接的空闲时间。
 *
 * <p>会话续期依赖 Redis 中的登录状态。探活只检查连接，不读取或续期用户会话。
 * 探测失败时只记录调试日志，后续会话请求仍可能遇到连接异常。
 */
@Slf4j
@Component
public class RedisConnectionKeepalive {

    private final RedisConnectionFactory connectionFactory;

    public RedisConnectionKeepalive(RedisConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
    }

    /**
     * 首次探测延迟 10 秒，之后从上一次执行结束起等待 30 秒再探测。
     */
    @Scheduled(fixedDelay = 30_000L, initialDelay = 10_000L)
    public void ping() {
        try (RedisConnection connection = connectionFactory.getConnection()) {
            connection.ping();
        } catch (Exception e) {
            // 本轮不重试，等待下一次调度。
            log.debug("Redis keepalive ping failed (will self-heal via auto-reconnect): {}", e.getMessage());
        }
    }
}
