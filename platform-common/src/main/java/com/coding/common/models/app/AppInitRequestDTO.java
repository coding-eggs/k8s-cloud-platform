package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

import java.util.Map;

/** platform-api → k8s-server：跑一次中间件初始化（一次性 Job）。 */
@Schema(description = "运行一次中间件初始化任务的请求")
@Data
public class AppInitRequestDTO {

    @Schema(description = "应用执行上下文")
    private AppExecutionContext context;
    @Schema(description = "集群标识")
    private String clusterId;

    @Schema(description = "命名空间名称")
    private String namespace;

    /** Job / ConfigMap 名（平台生成，带版本号，便于重试时不撞名） */
    @Schema(description = "Job / ConfigMap 名（平台生成，带版本号，便于重试时不撞名）")
    private String jobName;

    /** 中间件 code：mysql / postgresql / redis / elasticsearch / kafka */
    @Schema(description = "中间件 code：mysql / postgresql / redis / elasticsearch / kafka")
    private String code;

    /** 脚本/命令/JSON（进 ConfigMap，不进 Job 清单本身） */
    @Schema(description = "脚本/命令/JSON（进 ConfigMap，不进 Job 清单本身）")
    private String payload;

    @Schema(description = "Secret 名称")
    private String secretName;

    /** 字面用户名（mysql: root；es: elastic） */
    @Schema(description = "字面用户名（mysql: root；es: elastic）")
    private String username;

    /** Secret 里用户名的键（postgres / rabbitmq 用） */
    @Schema(description = "Secret 里用户名的键（postgres / rabbitmq 用）")
    private String usernameKey;

    /** Secret 里口令的键 */
    @Schema(description = "Secret 里口令的键")
    private String passwordKey;

    /** 普通环境变量（HOST / PORT / BOOTSTRAP / URL） */
    @Schema(description = "普通环境变量（HOST / PORT / BOOTSTRAP / URL）")
    private Map<String, String> env;
}
