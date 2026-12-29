package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Harbor 安装参数（仅 harborRegistry 的组件）。
 *
 * <p>暴露方式三选一：{@code route}（HTTPRoute，**必须域名**）、{@code loadBalancer}
 * 与 {@code nodePort}（可直接用 IP）。它同时决定 Service/HTTPRoute 与 {@code externalURL} ——
 * 后者是 Harbor token 服务返回给 docker 客户端的地址，写错就会「登录成功但 push 失败」。
 */
@Schema(description = "Harbor 安装参数")
@Data
@NoArgsConstructor
public class HarborInstallRequest {

    /** route / loadBalancer / nodePort（默认 nodePort） */
    @Schema(description = "route / loadBalancer / nodePort（默认 nodePort）")
    private String exposeMode;

    /** 访问地址：route 用域名；另两种用节点/LB 的 IP 或域名（不带端口） */
    @Schema(description = "访问地址：route 用域名；另两种用节点/LB 的 IP 或域名（不带端口）")
    private String host;

    /** nodePort 模式的 NodePort（默认 30002） */
    @Schema(description = "nodePort 模式的 NodePort（默认 30002）")
    private Integer nodePort;

    /** loadBalancer 模式的 Service 端口（默认 80） */
    @Schema(description = "loadBalancer 模式的 Service 端口（默认 80）")
    private Integer port;

    /**
     * 对外用 HTTPS（默认 false = HTTP，与既有部署一致）。
     *
     * <p>route 模式：TLS 在 {@code istio-system/external-gateway} 的 443 listener 终止，Harbor 自身仍是 HTTP；
     * nodePort / loadBalancer 模式：Harbor 自己挂证书（chart 的 {@code expose.tls.certSource=secret}）。
     */
    @Schema(description = "对外用 HTTPS（默认 false = HTTP，与既有部署一致）")
    private Boolean https;

    /** HTTPS 的 Service 端口（默认 443） */
    @Schema(description = "HTTPS 的 Service 端口（默认 443）")
    private Integer httpsPort;

    /** HTTPS 的 NodePort（nodePort 模式用，默认 30443） */
    @Schema(description = "HTTPS 的 NodePort（nodePort 模式用，默认 30443）")
    private Integer httpsNodePort;

    /**
     * 证书链 PEM（**只作入参**：平台写成 Secret，不进 values、不进快照、不回显）。
     * 留空 = 沿用集群里已有的 {@code harbor-tls}（编辑重放时不重复上传）。
     */
    @Schema(description = "证书链 PEM（只作入参：平台写成 Secret，不进 values、不进快照、不回显）")
    private String tlsCert;

    /** 私钥 PEM（同上） */
    @Schema(description = "私钥 PEM（同上）")
    private String tlsKey;

    /**
     * 出网代理（{@code http://host:port}）。
     *
     * <p>为什么要它：镜像复制、漏洞扫描都是 **Harbor 在集群里**发起的，节点直接够不到上游
     * （典型是 docker.io 被墙）时，得让 core / jobservice / trivy 走代理。
     * 留空 = 不配代理（chart 默认）。
     */
    @Schema(description = "出网代理（http://host:port）")
    private String httpProxy;

    /** HTTPS 代理（一般是同一个地址；留空则只配 httpProxy） */
    @Schema(description = "HTTPS 代理（一般是同一个地址；留空则只配 httpProxy）")
    private String httpsProxy;

    /** 不走代理的地址（逗号分隔）；留空 = 平台给一份「集群内 + 内网」的默认值 */
    @Schema(description = "不走代理的地址（逗号分隔）；留空 = 平台给一份「集群内 + 内网」的默认值")
    private String noProxy;

    /** 数据库来源：internal / external */
    @Schema(description = "数据库来源：internal / external")
    private String databaseMode;

    @Schema(description = "数据库主机")
    private String dbHost;

    @Schema(description = "数据库端口")
    private Integer dbPort;

    @Schema(description = "数据库用户名")
    private String dbUsername;

    /** 库名，默认 registry（外部库需预先建好） */
    @Schema(description = "库名，默认 registry（外部库需预先建好）")
    private String dbName;

    /** disable / require / verify-ca / verify-full */
    @Schema(description = "数据库SSL模式（disable / require / verify-ca / verify-full）")
    private String dbSslMode;

    /**
     * 外部数据库口令：**只作为入参**，由 k8s-server 写进 Secret，不进 values 快照、不回显。
     * 编辑时留空 = 沿用已有 Secret。
     */
    @Schema(description = "外部数据库口令：只作为入参，由 k8s-server 写进 Secret，不进 values 快照、不回显")
    private String dbPassword;

    /** Redis 来源：internal / external */
    @Schema(description = "Redis 来源：internal / external")
    private String redisMode;

    /** 外部 Redis 地址 host:port（sentinel 列表暂不支持） */
    @Schema(description = "外部 Redis 地址 host:port（sentinel 列表暂不支持）")
    private String redisAddr;

    /** ACL 用户名（可空 = default 用户） */
    @Schema(description = "ACL 用户名（可空 = default 用户）")
    private String redisUsername;

    /** 外部 Redis 口令：同 dbPassword，只作入参 */
    @Schema(description = "外部 Redis 口令：同 dbPassword，只作入参")
    private String redisPassword;

    /** 暂停 Core、Jobservice 和 Registry，供管理员手工恢复 PostgreSQL。 */
    @Schema(description = "暂停 Core、Jobservice 和 Registry，供管理员手工恢复 PostgreSQL")
    private Boolean migrationPaused;

    /** 老调用与默认值：nodePort 模式 + 30002 + 80 + 内置数据库/Redis */
    public HarborInstallRequest(String host) {
        this("nodePort", host, 30002, 80);
    }

    /**
     * 按入口参数初始化 Harbor，数据库和 Redis 默认使用内部实例。
     * 数据库端口预置为 5432，库名为 {@code registry}，SSL 模式为 {@code disable}。
     *
     * @param exposeMode 对外暴露方式
     * @param host 不含端口的访问域名或地址
     * @param nodePort NodePort 模式的节点端口
     * @param port LoadBalancer 模式的服务端口
     */
    public HarborInstallRequest(String exposeMode, String host, Integer nodePort, Integer port) {
        this.exposeMode = exposeMode;
        this.host = host;
        this.nodePort = nodePort;
        this.port = port;
        this.databaseMode = "internal";
        this.dbPort = 5432;
        this.dbName = "registry";
        this.dbSslMode = "disable";
        this.redisMode = "internal";
    }
}
