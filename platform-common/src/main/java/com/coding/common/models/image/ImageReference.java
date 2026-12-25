package com.coding.common.models.image;

import java.util.Set;

/**
 * 一个容器镜像引用（{@code [registry/]repository[:tag|@digest]}）的解析与镜像仓库改写。
 *
 * <p>镜像来源纳管（2026-10-28）的核心规则，纯函数、可单测：
 * <pre>
 *   redis:7.2                      → &lt;harbor&gt;/&lt;project&gt;/docker.io/library/redis:7.2
 *   quay.io/opstree/redis:v7.0.15  → &lt;harbor&gt;/&lt;project&gt;/quay.io/opstree/redis:v7.0.15
 * </pre>
 *
 * <p>规则要点：
 * <ul>
 *   <li>没有主机名的引用按 {@code docker.io} 补全，单段仓库补 {@code library/}（与 docker 客户端一致）；</li>
 *   <li><b>保留上游主机名</b>作为路径的第一段，不同上游的同名仓库（redis）不会撞；</li>
 *   <li><b>幂等</b>：已经指向目标仓库的引用原样返回，重复改写不会叠加前缀。</li>
 * </ul>
 *
 * @param registry 镜像仓库主机地址
 * @param repository 仓库内的镜像路径
 * @param tagOrDigest 镜像标签或摘要
 * @param original 原始镜像引用
 */
public record ImageReference(String registry, String repository, String tagOrDigest, String original) {

    /** 常见上游主机：只用于「看起来像镜像」的判断，不参与改写 */
    private static final Set<String> KNOWN_HOSTS = Set.of(
            "docker.io", "registry-1.docker.io", "quay.io", "ghcr.io",
            "registry.k8s.io", "docker.elastic.co", "gcr.io", "k8s.gcr.io");

    /** 拆分镜像引用中的仓库路径和版本信息。 */
    public static ImageReference parse(String image) {
        return parse(image, true);
    }

    /**
     * 解析一个**镜像路径前缀**，而不是完整镜像引用 —— 典型是 Istio 的
     * {@code global.hub: docker.io/istio}：chart 还会在它后面拼 {@code /pilot:1.31.3}。
     *
     * <p>与 {@link #parse(String)} 唯一的区别是**不做 docker.io 的 {@code library/} 补全**。
     * 按完整镜像解析 {@code docker.io/istio} 会把 {@code istio} 当成单段仓库，补出
     * {@code docker.io/library/istio}，拼完就成了
     * {@code harbor.ackcp.cloud/docker.io/library/istio/pilot:1.31.3}
     * —— Harbor 里没有这个路径（2026-10-29 真集群撞到：重建 Istio 时 pilot 拉不到）。
     */
    public static ImageReference parsePrefix(String image) {
        return parse(image, false);
    }

    /** 拆分镜像引用中的仓库路径和版本信息。 */
    static ImageReference parse(String image, boolean normalizeOfficial) {
        String s = image == null ? "" : image.trim();
        String tag = "";
        int at = s.indexOf('@');
        if (at >= 0) {
            tag = s.substring(at);
            s = s.substring(0, at);
        } else {
            int colon = s.lastIndexOf(':');
            // 「冒号在最后一个 / 之后」才是 tag：quay.io:5000/a 里的冒号是主机端口
            if (colon > s.lastIndexOf('/')) {
                tag = s.substring(colon);
                s = s.substring(0, colon);
            }
        }
        boolean explicitHost = hasExplicitHost(s);
        String registry;
        String repo;
        if (explicitHost) {
            int slash = s.indexOf('/');
            registry = s.substring(0, slash);
            repo = s.substring(slash + 1);
        } else {
            registry = "docker.io";
            repo = s;
        }
        if (normalizeOfficial && "docker.io".equals(registry) && !repo.contains("/")) {
            repo = "library/" + repo;
        }
        return new ImageReference(registry, repo, tag, image == null ? "" : image.trim());
    }

    /**
     * 改写成本平台 Harbor 里的地址：{@code <harborHost>[/<project>]/<上游主机>/<仓库路径><tag|digest>}。
     *
     * <p>默认 {@code project} 为空 —— Harbor 的复制规则只能把镜像放进「项目/源仓库」，
     * 没法在中间插一段上游主机名，所以**一个上游一个项目**（项目名就是上游主机，如 {@code quay.io}），
     * 路径正好是 {@code harbor.ackcp.cloud/quay.io/opstree/redis}。
     * 填了 {@code project} 就退化成 {@code <harbor>/<project>/<上游主机>/<仓库>}（这种布局只能手工搬）。
     *
     * @param harborHost 形如 {@code harbor.ackcp.cloud}（**不带 scheme**：镜像引用里没有 scheme）
     */
    public String mirror(String harborHost, String project) {
        if (harborHost == null || harborHost.isBlank() || registry.equalsIgnoreCase(harborHost)) {
            return original;   // 幂等：已经在我们自己的仓库里
        }
        // 上游主机直接当路径段（默认就是一上游一项目）；带端口的私有仓库要把冒号换掉，
        // Harbor 的项目名/仓库路径都不允许冒号
        return prefix(harborHost, project) + "/" + registry.replace(':', '_')
                + "/" + repository + tagOrDigest;
    }

    /** {@code <host>} 或 {@code <host>/<project>}：项目留空 = 一上游一项目 */
    public static String prefix(String harborHost, String project) {
        String host = harborHost == null ? "" : harborHost.trim();
        String p = project == null ? "" : project.trim();
        return p.isEmpty() ? host : host + "/" + p;
    }

    /**
     * 判断一个 values 里的字符串「像不像镜像引用」——给 values 递归改写做白名单。
     *
     * <p>要求：有 tag/digest、有显式主机名、或至少是多段路径；URL、绝对路径、单词（如
     * {@code IfNotPresent}）都排除。
     */
    public static boolean looksLikeImage(String value) {
        if (value == null) {
            return false;
        }
        String s = value.trim();
        if (s.isEmpty() || s.contains(" ") || s.contains("://")
                || s.startsWith("/") || s.startsWith(".") || s.startsWith("-")) {
            return false;
        }
        if (!s.matches("[A-Za-z0-9][A-Za-z0-9._/:@-]*")) {
            return false;
        }
        ImageReference ref = parse(s);
        boolean tagged = !ref.tagOrDigest().isEmpty();
        boolean multiSegment = s.contains("/");
        return tagged || hasExplicitHost(s) || multiSegment;
    }

    /** 第一段是不是主机名（含 . 或 : 或 localhost）——docker 的判定规则 */
    static boolean hasExplicitHost(String image) {
        int slash = image.indexOf('/');
        if (slash < 0) {
            return false;
        }
        String first = image.substring(0, slash);
        return first.contains(".") || first.contains(":") || "localhost".equals(first)
                || KNOWN_HOSTS.contains(first);
    }
}
