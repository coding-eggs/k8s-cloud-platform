package com.coding.common.models.pipeline;

import io.swagger.v3.oas.annotations.media.Schema;

/**
 * 已授权的流水线连接。预览和保存校验只传连接元数据，运行时才传解密后的认证信息。
 * 凭据只用于创建挂载的 Secret，不能写入脚本、日志和渲染结果。
 *
 * @param id 连接标识
 * @param endpoint 服务地址
 * @param username 认证用户名
 * @param secret 已解密的认证凭据
 * @param project 仓库项目
 * @param anonymous 是否已明确配置匿名认证，预览缺少密钥不代表匿名
 */
@Schema(description = "流水线渲染时使用的已授权连接与认证信息")
public record PipelineConnectionRef(
        @Schema(description = "连接标识") String id,
        @Schema(description = "服务地址") String endpoint,
        @Schema(description = "认证用户名") String username,
        @Schema(description = "已解密的认证凭据") String secret,
        @Schema(description = "连接绑定的镜像项目，未绑定时为空") String project,
        @Schema(description = "连接已明确配置为匿名访问") boolean anonymous) {

    /** 未明确声明匿名时，缺少凭据的引用只能用于预览。 */
    public PipelineConnectionRef(String id, String endpoint, String username, String secret, String project) {
        this(id, endpoint, username, secret, project, false);
    }

    @Override
    public String toString() {
        return "PipelineConnectionRef[id=" + id + ", anonymous=" + anonymous + "]";
    }

    /** 老形状（无项目）：测试与手建连接的兼容构造。 */
    public PipelineConnectionRef(String id, String endpoint, String username, String secret) {
        this(id, endpoint, username, secret, null);
    }

    /**
     * 镜像引用里的项目段：{@code <host>} 后要接的那个名字。
     * <p>没有项目、或用户已经自己写了项目段（{@code platform/xxx}）时返回 null ——
     * 让调用方知道"不用再加"。
     *
     * @param repo 用户填的仓库路径（可能已带项目段）
     */
    public String missingProjectFor(String repo) {
        String p = project == null ? "" : project.trim();
        String r = repo == null ? "" : repo.trim();
        if (p.isEmpty()) {
            return null;
        }
        return r.equals(p) || r.startsWith(p + "/") ? null : p;
    }

    /**
     * 这条连接对应的**主机名**（去掉 scheme 与路径）：镜像引用、{@code .netrc} 的 machine、
     * docker {@code config.json} 的 auths 键要的都是它。
     *
     * <p>⚠️ <b>别把 endpoint 直接拼进镜像地址</b>：endpoint 是 URL（Harbor 那条现在是
     * {@code https://harbor.ackcp.cloud}），拼出来是 {@code https://…/proj/app:tag}，
     * buildah/docker 一律报 {@code invalid reference format}（2026-10-29 真跑撞到）。
     * 镜像引用里只允许 {@code host[:port]/repo[:tag]}，没有 scheme 这一层。
     */
    public String host() {
        return hostOf(endpoint);
    }

    /** endpoint → 主机名：{@code https://harbor.x:8443/path} → {@code harbor.x:8443}，裸 host 原样返回。 */
    public static String hostOf(String endpoint) {
        String e = endpoint == null ? "" : endpoint.trim();
        int scheme = e.indexOf("://");
        if (scheme >= 0) {
            e = e.substring(scheme + 3);
        }
        int slash = e.indexOf('/');
        return slash >= 0 ? e.substring(0, slash) : e;
    }
}
