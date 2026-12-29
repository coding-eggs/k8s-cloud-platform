package com.coding.common.audit;

import com.coding.common.security.AuthContext;
import com.coding.data.mapper.system.PlatformAuditLogMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import tools.jackson.databind.json.JsonMapper;

/**
 * servlet 业务服务（platform-api、platform-auth）的审计与身份工具：写操作切面、独立事务写入、
 * fail-open 门面、SpEL 目标解析、token 身份视图。
 *
 * <p><b>故意不是 {@code @Configuration}</b>：api / auth / k8s-server 都扫描 {@code com.coding.common}，
 * 打了注解 k8s-server 也会被装上审计切面与写表 bean —— 它零业务逻辑，既没有审计语义也不该写这张表。
 * 只靠 {@code @ConditionalOnWebApplication(SERVLET)} 挡不住它（k8s-server 也是 servlet）。
 * 所以由需要的服务显式 {@code @Import(ServletAuditConfiguration.class)}（@Bean 以 lite 模式注册）。
 */
public class ServletAuditConfiguration {

    /**
     * 为审计切面提供当前请求的用户身份，与 JWT 认证转换器使用相同的用户信息字段。
     *
     * @param jsonMapper 将令牌中的用户信息转换为平台用户对象
     * @param dataKey JWT 中存放用户信息的字段名，默认为 {@code data}
     * @return 从认证上下文读取用户和租户信息的工具
     */
    @Bean
    public AuthContext authContext(JsonMapper jsonMapper, @Value("${jwt.data-key:data}") String dataKey) {
        return new AuthContext(jsonMapper, dataKey);
    }

    /**
     * 将审计写入注册为独立的 Bean，使记录器调用写入方法时能通过事务代理开启新事务。
     *
     * @param mapper 保存平台审计记录的映射器
     * @return 使用独立事务写入审计记录的组件
     */
    @Bean
    public AuditWriter auditWriter(PlatformAuditLogMapper mapper) {
        return new AuditWriter(mapper);
    }

    /**
     * 隔离审计写入故障。普通写入异常只记脱敏日志，{@code Error} 交给上层处理。
     *
     * @param writer 在独立事务中保存审计记录的写入组件
     * @return 供审计切面和后台任务使用的记录器
     */
    @Bean
    public AuditRecorder auditRecorder(AuditWriter writer) {
        return new AuditRecorder(writer);
    }

    /**
     * 为审计切面提供目标解析器，支持业务层用已校验的实际目标覆盖请求参数中的归属信息。
     *
     * @return 解析目标名称、租户、集群和命名空间的组件
     */
    @Bean
    public AuditTargetResolver auditTargetResolver() {
        return new AuditTargetResolver();
    }

    /**
     * 为标注 {@code @Auditable} 的方法记录执行结果。业务失败时保留并重新抛出原异常。
     *
     * @param recorder 写入审计记录并处理普通写入异常的记录器
     * @param authContext 提供当前操作者身份的认证上下文
     * @param targetResolver 解析操作目标及其归属的组件
     * @return 记录操作成功或失败的审计切面
     */
    @Bean
    public AuditAspect auditAspect(AuditRecorder recorder, AuthContext authContext, AuditTargetResolver targetResolver) {
        return new AuditAspect(recorder, authContext, targetResolver);
    }
}
