package com.coding.platformapi;

import com.coding.common.audit.ServletAuditConfiguration;
import com.coding.common.lock.DistributedLockConfiguration;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * 平台管理 API：集群纳管、租户管理、命名空间分配、RBAC 模板管理
 */
@EnableScheduling
@EnableTransactionManagement
@ComponentScan(basePackages = {"com.coding.platformapi", "com.coding.common", "com.coding.data"})
@Import({ServletAuditConfiguration.class, DistributedLockConfiguration.class})
@MapperScan({
        "com.coding.data.mapper",
})
@SpringBootApplication
public class PlatformApiApplication {

    /** 启动 platform-api 服务并初始化 Spring 应用上下文。 */
    public static void main(String[] args) {
        SpringApplication.run(PlatformApiApplication.class, args);
    }
}
