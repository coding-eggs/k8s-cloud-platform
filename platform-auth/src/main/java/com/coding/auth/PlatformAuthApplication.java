package com.coding.auth;

import com.coding.common.audit.ServletAuditConfiguration;
import com.coding.common.components.JwkService;
import com.nimbusds.jose.jwk.JWK;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.source.JWKSource;
import com.nimbusds.jose.proc.SecurityContext;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.ComponentScans;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

import java.util.List;

/** 认证服务的 Spring Boot 入口，提供签发令牌使用的 JWK 来源。 */
@EnableScheduling
@EnableTransactionManagement
@ComponentScan(basePackages = {"com.coding.common", "com.coding.auth", "com.coding.data"})
@MapperScan({
        "com.coding.data.mapper",
})
@SpringBootApplication
// 内部接口（客户端管理、JWK 生成）的写操作审计：common 里刻意不打 @Configuration（k8s-server 也扫 com.coding.common）
@Import(ServletAuditConfiguration.class)
public class PlatformAuthApplication {

    /** 启动 platform-auth 服务并初始化 Spring 应用上下文。 */
    public static void main(String[] args) {
        SpringApplication.run(PlatformAuthApplication.class, args);
    }


    // 每次选择密钥时通过 JwkService 从数据库加载密钥列表，再按调用方提供的选择器筛选。
    @Bean
    public JWKSource<SecurityContext> jwkSource(JwkService jwkService) {
        return (jwkSelector, securityContext) -> {
            List<JWK> jwkList = jwkService.loadAllJwkFromDb();
            JWKSet jwkSet = new JWKSet(jwkList);
            return jwkSelector.select(jwkSet);
        };
    }
}
