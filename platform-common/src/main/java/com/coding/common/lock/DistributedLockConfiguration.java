package com.coding.common.lock;

import org.redisson.Redisson;
import org.redisson.api.RedissonClient;
import org.redisson.client.codec.StringCodec;
import org.redisson.config.BaseConfig;
import org.redisson.config.Config;
import org.springframework.boot.data.redis.autoconfigure.DataRedisConnectionDetails;
import org.springframework.boot.data.redis.autoconfigure.DataRedisProperties;
import org.springframework.boot.ssl.SslBundle;
import org.springframework.context.annotation.Bean;
import org.springframework.util.StringUtils;
import org.springframework.web.util.UriComponentsBuilder;

import java.util.List;

/** 由使用分布式锁的服务显式 @Import，复用该服务的 Spring Redis 连接配置。 */
public class DistributedLockConfiguration {

    /** 提供统一的分布式锁执行入口。 */
    @Bean
    public DistributedLockExecutor distributedLockExecutor(RedissonClient redis) {
        return new DistributedLockExecutor(redis);
    }

    /** 根据 Redis 连接配置构造分布式锁使用的 Redisson 客户端。 */
    @Bean(destroyMethod = "shutdown")
    public RedissonClient redissonClient(DataRedisConnectionDetails redis, DataRedisProperties properties) {
        SslBundle ssl = redis.getSslBundle();
        boolean tls = ssl != null || (properties.getUrl() != null && properties.getUrl().startsWith("rediss://"));
        Config config = new Config().setLazyInitialization(true).setCodec(StringCodec.INSTANCE);
        if (StringUtils.hasText(redis.getUsername())) {
            config.setUsername(redis.getUsername());
        }
        if (StringUtils.hasText(redis.getPassword())) {
            config.setPassword(redis.getPassword());
        }
        if (ssl != null) {
            config.setSslKeyManagerFactory(ssl.getManagers().getKeyManagerFactory());
            config.setSslTrustManagerFactory(ssl.getManagers().getTrustManagerFactory());
            config.setSslProtocols(ssl.getOptions().getEnabledProtocols());
            config.setSslCiphers(ssl.getOptions().getCiphers());
        }
        String scheme = tls ? "rediss" : "redis";
        BaseConfig<?> server;
        if (redis.getSentinel() != null) {
            DataRedisConnectionDetails.Sentinel sentinel = redis.getSentinel();
            server = config.useSentinelServers().setMasterName(sentinel.getMaster()).setDatabase(sentinel.getDatabase())
                    .setSentinelUsername(sentinel.getUsername()).setSentinelPassword(sentinel.getPassword())
                    .addSentinelAddress(addresses(scheme, sentinel.getNodes()));
        } else if (redis.getCluster() != null) {
            server = config.useClusterServers().addNodeAddress(addresses(scheme, redis.getCluster().getNodes()));
        } else if (redis.getMasterReplica() != null) {
            server = config.useReplicatedServers().setDatabase(properties.getDatabase())
                    .addNodeAddress(addresses(scheme, redis.getMasterReplica().getNodes()));
        } else {
            DataRedisConnectionDetails.Standalone endpoint = redis.getStandalone();
            server = config.useSingleServer().setAddress(address(scheme, endpoint.getHost(), endpoint.getPort()))
                    .setDatabase(endpoint.getDatabase())
                    .setConnectionMinimumIdleSize(1).setSubscriptionConnectionMinimumIdleSize(1);
        }
        if (properties.getConnectTimeout() != null) {
            server.setConnectTimeout(Math.toIntExact(properties.getConnectTimeout().toMillis()));
        }
        if (properties.getTimeout() != null) {
            server.setTimeout(Math.toIntExact(properties.getTimeout().toMillis()));
        }
        return Redisson.create(config);
    }

    private static String[] addresses(String scheme, List<DataRedisConnectionDetails.Node> nodes) {
        return nodes.stream().map(node -> address(scheme, node.host(), node.port())).toArray(String[]::new);
    }

    private static String address(String scheme, String host, int port) {
        return UriComponentsBuilder.newInstance().scheme(scheme).host(host).port(port).build().toUri().toString();
    }
}
