package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.platformapi.middleware.ElasticsearchProductHandler;
import com.coding.platformapi.middleware.KafkaProductHandler;
import com.coding.platformapi.middleware.MiddlewareProductHandler;
import com.coding.platformapi.middleware.MilvusProductHandler;
import com.coding.platformapi.middleware.MysqlProductHandler;
import com.coding.platformapi.middleware.NacosProductHandler;
import com.coding.platformapi.middleware.PostgresqlProductHandler;
import com.coding.platformapi.middleware.RabbitmqProductHandler;
import com.coding.platformapi.middleware.RedisProductHandler;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/** 为服务层单元测试复用同一组外部依赖。产品装配另由真实 Spring 扫描验证。 */
final class MiddlewareTestProducts {
    private MiddlewareTestProducts() {
    }

    static Map<String, MiddlewareProductHandler> products(PlatformMiddlewareInstanceMapper instances,
                                                          ObjectStorageService storage,
                                                          ClusterComponentService components) {
        JsonMapper mapper = JsonMapper.builder().build();
        return Map.of(
                "redis", new RedisProductHandler(),
                "mysql", new MysqlProductHandler(),
                "postgresql", new PostgresqlProductHandler(),
                "elasticsearch", new ElasticsearchProductHandler(mapper),
                "rabbitmq", new RabbitmqProductHandler(),
                "kafka", new KafkaProductHandler(),
                "nacos", new NacosProductHandler(instances),
                "milvus", new MilvusProductHandler(storage, components, mapper));
    }
}
