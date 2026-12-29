package com.coding.k8sserver.chart;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.k8sserver.helm.HelmResult;
import com.coding.k8sserver.helm.HelmRunner;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.stream.Stream;

/**
 * 拉取 chart 包（{@code helm pull}）并校验 digest。
 *
 * <p>下载的是 **tgz**，不展开：{@code helm template} / {@code helm upgrade} 都直接接受打包后的 chart 路径，
 * 少一层解压就少一类路径漏洞。
 *
 * <p>digest 语义：tar.gz 文件的 sha256（前缀 {@code sha256:}）。上架时记录、安装时逐字节比对 ——
 * 这是"上架时看过的 chart"和"装的时候拿到的 chart"是同一种东西的唯一证据。
 */
@Component
public class ChartFetcher {

    private final HelmRunner helm;
    private final Path workDir;
    private final long maxBytes;

    /**
     * 每次拉取 Chart 时在 JVM 临时目录下创建独立目录。下载完成后按压缩包大小检查上限。
     *
     * @param helm 执行 Chart 拉取的 Helm 客户端
     * @param maxBytes 允许的单个 tgz 文件大小上限，单位为字节
     */
    @Autowired
    public ChartFetcher(HelmRunner helm,
                        @Value("${platform.chart.max-size-bytes:52428800}") long maxBytes) {
        this(helm, Path.of(System.getProperty("java.io.tmpdir")), maxBytes);
    }

    ChartFetcher(HelmRunner helm, Path workDir, long maxBytes) {
        this.helm = helm;
        this.workDir = workDir;
        this.maxBytes = maxBytes;
    }

    /** 获取供后续检查或安装使用的 Chart。 */
    public FetchedChart fetch(ChartRef ref) {
        Path dir;
        try {
            dir = Files.createTempDirectory(workDir, "chart-");
        } catch (IOException e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "无法创建 chart 临时目录，请检查服务端存储空间及写入权限", e);
        }
        List<String> args = new ArrayList<>();
        args.add("pull");
        if ("HARBOR".equalsIgnoreCase(ref.source()) && ref.ref() != null && ref.ref().startsWith("oci://")) {
            args.add(ref.ref());
        } else {
            args.add(ref.chartName());
            args.add("--repo");
            args.add(ref.ref());
        }
        args.add("--version");
        args.add(ref.version());
        args.add("--destination");
        args.add(dir.toString());
        if (ref.username() != null && !ref.username().isBlank()) {
            args.add("--username");
            args.add(ref.username());
            args.add("--password");
            args.add(ref.password() == null ? "" : ref.password());
        }
        HelmResult result = helm.pull(args);
        if (!result.ok()) {
            // Helm 输出可能含带凭据的仓库地址，只提示失败步骤。
            throw new CloudPlatformException(EnumResponseType.ERROR, "拉取 chart 失败，请检查仓库、版本和访问凭据");
        }
        Path tgz;
        try (Stream<Path> files = Files.list(dir)) {
            tgz = files.filter(p -> p.getFileName().toString().endsWith(".tgz")).findFirst()
                    .orElseThrow(() -> new CloudPlatformException(EnumResponseType.ERROR,
                            "helm pull 未产出 chart 包（" + ref.chartName() + " " + ref.version() + "）"));
            long size = Files.size(tgz);
            if (size > maxBytes) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "chart 体积 " + size + " 字节超过上限 " + maxBytes + " 字节");
            }
        } catch (IOException e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "读取 chart 包失败，请检查文件状态", e);
        }
        // 以实际下载的压缩包计算摘要，目录指定了摘要时必须一致才能交给 Helm。
        String digest = "sha256:" + hex(sha256(tgz));
        if (ref.digest() != null && !ref.digest().isBlank() && !ref.digest().equals(digest)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "chart digest 与目录记录不一致（期望 " + ref.digest() + "，实际 " + digest + "）");
        }
        return new FetchedChart(tgz, digest);
    }

    private static byte[] sha256(Path file) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file));
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "计算 chart 包 digest 失败", e);
        }
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().formatHex(bytes);
    }

    /**
     * 本次拉取的 chart（tgz 在临时目录，调用方负责清理）
     *
     * @param tgz Chart 压缩包内容
     * @param digest 压缩包摘要
     */
    public record FetchedChart(Path tgz, String digest) {
    }

    /**
     * chart 引用：source=HARBOR 时 ref 是 OCI 地址，否则 ref 是 HTTP repo URL。
     *
     * @param source Chart 来源
     * @param ref Chart 引用地址
     * @param chartName Chart 名称
     * @param version Chart 版本
     * @param digest Chart 摘要
     * @param username 仓库用户名
     * @param password 仓库密码
     */
    public record ChartRef(String source, String ref, String chartName, String version,
                           String digest, String username, String password) {
    }
}
