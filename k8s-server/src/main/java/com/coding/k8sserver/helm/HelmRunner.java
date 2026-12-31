package com.coding.k8sserver.helm;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;

/**
 * 执行 helm（S3.6）。唯一一个"平台自己往集群写"的原语。
 *
 * <p><b>安全</b>：helm 需要 kubeconfig 文件 —— 明文只落在 0600 的临时文件里，方法返回前删除；
 * 日志绝不打印内容。
 *
 * <p><b>Helm 4</b>：升级失败回滚用 {@code --rollback-on-failure}（3.x 的 {@code --atomic} 已不存在）；
 * 首次安装失败**不卸载**，用 {@code --wait} 等就绪、把现场留下（见 {@code apply}）。
 *
 * <p><b>预检分级</b>：{@link #render} 是硬门禁（不连集群）；{@link #dryRunServer} 由调用方按警告处理
 * （chart 同时装 CRD 与 CR 时会报假阴性）。
 */
@Slf4j
@Component
public class HelmRunner {

    private static final JsonMapper JSON = JsonMapper.builder().build();
    // Helm 4 的 auto 会沿用上次的客户端更新方式（包括 Helm 3 的历史版本）。
    // force-conflicts 只能与服务端更新一起用，失败自动回滚也会继承这两个参数。
    private static final List<String> SERVER_APPLY = List.of("--server-side=true", "--force-conflicts");

    private final String binary;
    /** 测试注入：非空时命令以这个前缀开头（通常是 java -cp ... FakeHelm） */
    private final List<String> commandPrefix;
    private final Map<String, String> extraEnv;
    /** 临时 kubeconfig 的落点；测试注入 @TempDir 才能断言"确实删了" */
    private final Path tempDir;
    /** 单次 helm 调用的超时（超过则 destroyForcibly） */
    private final Duration timeout;

    // 升级和自动回滚各有独立的 10 分钟等待期。上游组件 HTTP 调用限时 30 分钟。
    @Value("${platform.components.helm-upgrade-timeout:25m}")
    private Duration componentUpgradeTimeout = Duration.ofMinutes(25);

    /** 生产构造器。类里有第二个构造器，Spring 不会自己挑 —— 必须标 @Autowired。 */
    @Autowired
    public HelmRunner(@Value("${platform.components.helm-binary:helm}") String binary,
                      @Value("${platform.components.helm-timeout:15m}") Duration timeout) {
        this(binary, null, Map.of(), Path.of(System.getProperty("java.io.tmpdir")), timeout);
    }

    /**
     * 测试注入构造器（公开是为了让 {@code chart} 包的 ChartFetcherTest 也能用假 helm）。
     * 生产代码只用上面的 {@link #HelmRunner(String, Duration)}。
     */
    public HelmRunner(String binary, List<String> commandPrefix, Map<String, String> extraEnv,
                      Path tempDir, Duration timeout) {
        this.binary = binary;
        this.commandPrefix = commandPrefix;
        this.extraEnv = extraEnv;
        this.tempDir = tempDir;
        this.timeout = timeout;
    }

    /**
     * 服务端 dry-run：**只作警告**。chart 同时装 CRD 与 CR 时（kube-prometheus-stack）会因
     * "CRD 尚不存在"报假阴性，当硬门禁会导致永远装不上。
     */
    public HelmResult dryRunServer(String kubeconfig, Path chartDir, Path valuesFile,
                                   String release, String namespace) {
        List<String> args = new ArrayList<>(List.of(
                "upgrade", "--install", release, chartDir.toString(),
                "--namespace", namespace, "--create-namespace",
                "--values", valuesFile.toString(),
                "--dry-run=server"));
        args.addAll(SERVER_APPLY);
        if (gpuRelease(release, namespace)) {
            args.add("--disable-openapi-validation");
        }
        return exec(kubeconfig, args);
    }

    private static boolean gpuRelease(String release, String namespace) {
        return "platform-gpu-operator".equals(release) && "gpu-operator".equals(namespace);
    }

    /** 客户端渲染校验（不连集群）—— 模板/values 错误在这一步硬失败 */
    public HelmResult renderLocal(Path chartDir, Path valuesFile, String namespace) {
        // 本地模板使用空集群配置，完整读取成功清单，非零退出仍走统一的错误限长。
        return exec("apiVersion: v1\nkind: Config\nclusters: []\ncontexts: []\nusers: []\n",
                renderArgs(chartDir, valuesFile, namespace, false), false);
    }

    /**
     * 渲染 Helm 资源清单。
     *
     * @param kubeconfig 供 Helm 使用的集群连接配置内容
     * @param chartDir 待渲染的 Chart 目录
     * @param valuesFile 本次传给 Helm 的 values 文件路径
     * @param namespace 资源所属的命名空间
     */
    public HelmResult render(String kubeconfig, Path chartDir, Path valuesFile, String namespace) {
        return render(kubeconfig, chartDir, valuesFile, namespace, false);
    }

    /**
     * 升级路径必须用 {@code --is-upgrade} 渲染：{@code helm template} 默认是 install 模式，
     * 而 {@code upgrade} 时 {@code .Release.IsUpgrade=true} —— 不传这个标志，预检看到的清单
     * 与真正落盘的可能不是同一份（复审 I4）。
     */
    public HelmResult render(String kubeconfig, Path chartDir, Path valuesFile, String namespace,
                             boolean upgrade) {
        // 通用渲染使用预检发布名，按升级标志选择模板分支，输出沿用默认截断设置。
        return exec(kubeconfig, renderArgs(chartDir, valuesFile, namespace, upgrade));
    }

    /**
     * 渲染**完整**清单（不截断 64KB），并带上集群真实的 capabilities。
     *
     * <p>只给 server-side apply 路径用：那条路径把渲染结果原样写进集群，
     * 截断后的清单会静默少装对象（Calico 的 CRD chart 渲染出来 3.5MB）。
     *
     * <p>{@code kubeVersion + apiVersions} 来自集群探测：{@code helm template} 默认用 helm 自带的
     * 版本（4.2.0 ≈ k8s 1.35），会把 {@code MutatingAdmissionPolicy} 渲染成 {@code v1beta1}；
     * 在 k8s 1.37（只有 {@code v1}）上 apply 直接报
     * {@code no matches for kind "MutatingAdmissionPolicy" in version "admissionregistration.k8s.io/v1beta1"}。
     */
    /** 不带集群 capabilities 的渲染（与 {@link #render} 同样的默认值，但输出不截断） */
    public HelmResult renderFull(String kubeconfig, Path chartDir, Path valuesFile, String namespace) {
        return renderFull(kubeconfig, chartDir, valuesFile, namespace, null, List.of());
    }

    /**
     * 读取完整的 Helm 渲染结果。
     *
     * @param kubeconfig 供 Helm 使用的集群连接配置内容
     * @param chartDir 待渲染的 Chart 目录
     * @param valuesFile 本次传给 Helm 的 values 文件路径
     * @param namespace 资源所属的命名空间
     * @param kubeVersion 模板渲染使用的 Kubernetes 版本，留空时不传版本选项
     * @param apiVersions 逐项传给 Helm 的集群 API 版本，供模板判断可用能力
     */
    public HelmResult renderFull(String kubeconfig, Path chartDir, Path valuesFile, String namespace,
                                 String kubeVersion, List<String> apiVersions) {
        List<String> args = renderArgs(chartDir, valuesFile, namespace, false);
        if (kubeVersion != null && !kubeVersion.isBlank()) {
            args.add("--kube-version");
            args.add(kubeVersion);
        }
        for (String apiVersion : apiVersions) {
            args.add("--api-versions");
            args.add(apiVersion);
        }
        return exec(kubeconfig, args, false);
    }

    private static List<String> renderArgs(Path chartDir, Path valuesFile, String namespace, boolean upgrade) {
        return renderArgs(chartDir, valuesFile, namespace, upgrade, "precheck");
    }

    /** 组件预检需要完整清单，避免大 Chart 的 DaemonSet 被日志截断。 */
    public HelmResult renderComponent(String kubeconfig, Path chartDir, Path valuesFile, String release,
                                      String namespace, boolean upgrade) {
        // 组件预检用实际发布名渲染并关闭输出截断，供后续检查全部工作负载。
        return exec(kubeconfig, renderArgs(chartDir, valuesFile, namespace, upgrade, release), false);
    }

    private static List<String> renderArgs(Path chartDir, Path valuesFile, String namespace, boolean upgrade, String release) {
        List<String> args = new ArrayList<>(List.of(
                "template", release, chartDir.toString(),
                "--namespace", namespace,
                "--values", valuesFile.toString()));
        if ("gpu-operator".equals(namespace) && chartDir.toString().contains("gpu-operator")) {
            args.add("--api-versions");
            args.add("resource.k8s.io/v1/DeviceClass");
        }
        if (upgrade) {
            args.add("--is-upgrade");
        }
        return args;
    }

    /**
     * 安装或升级。幂等：同一 release 上重复调用就是 upgrade。
     *
     * <p><b>失败时的行为按「有没有成功部署过」分两种</b>（2026-10-27 用户定）：
     * <ul>
     *   <li>**已经成功部署过** → {@code --rollback-on-failure}：升级失败回滚到上一个成功版本，
     *       别把能用的组件升成半截；</li>
     *   <li>**第一次装**（含上次失败留下的 failed release）→ 只用 {@code --wait}：失败**不卸载**，
     *       release 与已建出来的对象留在集群里。以前这里也加 rollback-on-failure，Helm 4 对
     *       install 的语义就是「失败即 uninstall」：装到一半的 PVC / Service 被拆掉，
     *       带 {@code resource-policy: keep} 的盘还得手工删了才能重试。留着现场再点一次
     *       「安装」走的就是 upgrade，能接着装。</li>
     * </ul>
     * 两种都会等资源就绪（Helm 4 里 {@code --rollback-on-failure} 也把 wait 默认成 watcher）。
     *
     * <p><b>{@code --force-conflicts}</b>：Helm 4 用 SSA 装 chart 里的 {@code crds/}，而
     * 手工 {@code helm install} 过的集群会留下 manager=helm、operation=Update 的 CRD ——
     * SSA 不认这个身份，报 "Apply failed with 3 conflicts: conflicts with \"helm\""。
     * 这些 CRD 是"卸载 release 后残留"的孤儿（Helm 从不删除 CRD，见 S1.2）。
     * 拿它们的所有权是安装 kube-prometheus-stack 这类带 CRD 的 chart 的前提；
     * 没有 force 时任何接管场景都会永远装不上，而 CR 实例（其他 operator 的 monitor 等）不受影响。
     */
    public HelmResult apply(String kubeconfig, Path chartDir, Path valuesFile,
                            String release, String namespace, Map<String, String> labels) {
        return applyComponent(kubeconfig, chartDir, valuesFile, release, namespace, labels, null);
    }

    /** 针对指定发布版本的实际清单执行就绪等待。 */
    @FunctionalInterface
    public interface ComponentWait {
        /**
         * 等待指定发布版本的资源就绪。
         *
         * @param manifest 从 Helm 读取的该版本实际资源清单
         * @param limit 本次就绪等待的时限
         * @return 等待结果，成功时输出内容用于页面提示
         */
        HelmResult await(String manifest, Duration limit);
    }

    /**
     * 按组件安装参数执行 Helm 变更。
     *
     * @param kubeconfig 供 Helm 使用的集群连接配置内容
     * @param chartDir 本次安装或升级的组件 Chart 目录
     * @param valuesFile 本次传给 Helm 的 values 文件路径
     * @param release 目标 Helm 发布名称
     * @param namespace 资源所属的命名空间
     * @param labels 附加到 Helm 发布记录的标签
     * @param wait 根据发布版本的实际清单等待组件资源就绪的回调
     */
    public HelmResult applyComponent(String kubeconfig, Path chartDir, Path valuesFile,
                                     String release, String namespace, Map<String, String> labels,
                                     ComponentWait wait) {
        return apply(kubeconfig, chartDir, valuesFile, release, namespace,
                new InstallOptions(false, false, labels), wait, componentUpgradeTimeout);
    }

    /**
     * 安装选项：租户路径要收掉 chart 自带的 CRD 与 hook。
     *
     * @param skipCrds 是否跳过 CRD 安装
     * @param noHooks 是否禁用 Helm 钩子
     * @param labels 发布标签
     */
    public record InstallOptions(boolean skipCrds, boolean noHooks, Map<String, String> labels) {
    }

    /**
     * 执行 Helm 发布操作并收集命令结果。
     *
     * @param kubeconfig 供 Helm 使用的集群连接配置内容
     * @param chartPath 本次安装或升级使用的 Chart 路径
     * @param valuesFile 本次传给 Helm 的 values 文件路径
     * @param release 目标 Helm 发布名称
     * @param namespace 资源所属的命名空间
     * @param options 控制是否跳过 CRD、禁用钩子及添加发布标签的选项
     */
    public HelmResult apply(String kubeconfig, Path chartPath, Path valuesFile,
                            String release, String namespace, InstallOptions options) {
        return apply(kubeconfig, chartPath, valuesFile, release, namespace, options, null, timeout);
    }

    /**
     * 执行 Helm 发布操作并收集命令结果。
     *
     * @param namespace 资源所属的命名空间
     */
    private HelmResult apply(String kubeconfig, Path chartPath, Path valuesFile,
                             String release, String namespace, InstallOptions options, ComponentWait wait,
                             Duration upgradeTimeout) {
        // 先把「中止/被杀打断」留下的 pending-* 收尾，否则下面这句 upgrade 一律被拒：
        // Error: another operation (install/upgrade/rollback) is in progress
        ReleaseHistory history = history(kubeconfig, release, namespace);
        // 遇到未完成的发布时优先回滚到已部署版本，无法恢复则终止本次升级。
        String recovered = recoverPendingRelease(kubeconfig, release, namespace, history);
        if (wait != null && recovered != null) {
            // 恢复会增加版本号，组件就绪检查需要以恢复后的历史为基准。
            history = history(kubeconfig, release, namespace);
        }
        boolean deployed = recovered != null || history.hasSuccessfulRevision();
        List<String> args = new ArrayList<>(List.of(
                "upgrade", "--install", release, chartPath.toString(),
                "--namespace", namespace,
                "--create-namespace",
                "--values", valuesFile.toString(),
                // Helm 4 的 rollback-on-failure 会强制把 hookOnly 改回 watcher。
                wait != null ? "--wait=hookOnly" : deployed ? "--rollback-on-failure" : "--wait",
                "--timeout", wait != null ? "5m" : "10m"));
        args.addAll(SERVER_APPLY);
        String marker = wait == null ? null : "platform-check-" + UUID.randomUUID();
        if (marker != null) {
            args.addAll(List.of("--description", marker));
        }
        // The GPU Operator pre-upgrade hook updates CRDs before the new GPUCluster is applied.
        if ("gpu-operator".equals(options.labels().get("platform.coding/component")) && gpuRelease(release, namespace)) {
            args.add("--disable-openapi-validation");
        }
        if (options.skipCrds()) {
            args.add("--skip-crds");
        }
        if (options.noHooks()) {
            args.add("--no-hooks");
        }
        if (!options.labels().isEmpty()) {
            List<String> kv = new ArrayList<>();
            options.labels().forEach((k, v) -> kv.add(k + "=" + v));
            args.add("--labels");
            args.add(String.join(",", kv));
        }
        HelmResult result = exec(kubeconfig, args, true, wait == null && deployed ? upgradeTimeout : timeout);
        if (wait != null) {
            return verifyComponent(kubeconfig, release, namespace, history, wait, result, marker);
        }
        if (recovered == null || result == null) {
            return result;
        }
        // 保留内部命令结果，向安装记录单独传递已经确认的恢复步骤。
        return new HelmResult(result.ok(), result.exitCode(),
                recovered + "\n" + (result.output() == null ? "" : result.output()), result.ok() ? null : recovered);
    }

    /** 核对组件发布结果。 */
    private HelmResult verifyComponent(String kubeconfig, String release, String namespace, ReleaseHistory before,
                                       ComponentWait wait, HelmResult upgrade, String marker) {
        long revision = before.latest() + 1;
        // 升级命令成功后再按预期的新版本读取清单并等待组件就绪，失败时保留命令结果。
        HelmResult result = upgrade.ok()
                ? awaitComponent(kubeconfig, release, namespace, revision, wait, Duration.ofMinutes(10))
                : upgrade;
        if (result.ok() || !before.hasSuccessfulRevision()) {
            return result;
        }

        // 预检失败没有创建新版本，或期间另有操作时，不能回滚别人的版本。
        ReleaseHistory current = history(kubeconfig, release, namespace);
        // Helm 自己报错时会用失败原因替换 description。非零退出绝不回滚已成功的版本。
        boolean ours = upgrade.ok() ? "deployed".equals(current.state()) && marker.equals(current.description())
                : "failed".equals(current.state()) && !upgrade.output().contains("another operation");
        if (current.latest() != revision || !ours) {
            String skipped = "未确认本次写入的版本，已跳过回滚，请核对 Helm 历史。";
            return new HelmResult(false, -1, result.output() + "。" + skipped, skipped);
        }
        long target = before.deployed() > 0 ? before.deployed() : before.superseded();
        List<String> args = new ArrayList<>(List.of("rollback", release, String.valueOf(target),
                "--namespace", namespace, "--wait=hookOnly", "--timeout", "5m"));
        args.addAll(SERVER_APPLY);
        HelmResult rollback = exec(kubeconfig, args);
        if (rollback.ok()) {
            // 回滚会创建新版本，用新版本的清单检查恢复结果，不能直接读取历史目标版本。
            rollback = awaitComponent(kubeconfig, release, namespace, revision + 1, wait, Duration.ofMinutes(5));
        }
        // 回滚的原始输出只供内部处理，操作记录只说明是否恢复和目标版本。
        String outcome = rollback.ok() ? "已回滚到版本 " + target : "回滚未完成，请核对 " + release;
        String hint = result.failureHint() == null ? outcome : result.failureHint() + "。" + outcome;
        String output = result.output() + "。" + outcome + (rollback.ok() ? "。" : "。 ") + rollback.output();
        return new HelmResult(false, -1, output, hint);
    }

    private HelmResult awaitComponent(String kubeconfig, String release, String namespace, long revision,
                                      ComponentWait wait, Duration limit) {
        HelmResult manifest = exec(kubeconfig, List.of("get", "manifest", release, "--namespace", namespace,
                "--revision", String.valueOf(revision)), false);
        if (!manifest.ok()) {
            return HelmResult.failed("无法读取 " + release + " 的发布清单");
        }
        try {
            // 将指定版本的清单和本次等待时限交给组件的就绪检查逻辑。
            return wait.await(manifest.output(), limit);
        } catch (RuntimeException e) {
            // 清单里可能有 Secret，不将解析器的原始报错写入操作记录。
            log.warn("组件 {} 就绪检查异常 {}", release, e.getClass().getSimpleName());
            return HelmResult.failed("无法核验 " + release + " 的资源状态，请检查集群连接和清单");
        }
    }

    /**
     * 区分最近发布和已部署版本的历史记录。
     *
     * @param state 发布状态
     * @param latest 最新修订号
     * @param deployed 已部署的修订号
     * @param superseded 已被替代的修订号
     * @param description 发布状态说明
     */
    private record ReleaseHistory(String state, long latest, long deployed, long superseded, String description) {
        boolean hasSuccessfulRevision() {
            return !"uninstalled".equals(state) && (deployed > 0 || superseded > 0);
        }
    }

    /** 首装失败时仍需引导 CRD。已部署过的采集器不能被不含 extraObjects 的首遍安装删除。 */
    public boolean hasSuccessfulRevision(String kubeconfig, String release, String namespace) {
        return history(kubeconfig, release, namespace).hasSuccessfulRevision();
    }

    // Helm 4 已移除 list --all。history 也能识别最新操作失败、旧版本仍为 deployed 的情形。
    private ReleaseHistory history(String kubeconfig, String release, String namespace) {
        HelmResult result = exec(kubeconfig, List.of("history", release, "--namespace", namespace,
                "-o", "json"), false);
        if (!result.ok()) {
            // 不存在的 release 也会返回非零退出码。再查名确认，不能把查询异常当成首次安装。
            HelmResult list = exec(kubeconfig, List.of("list", "--namespace", namespace,
                    "--filter", "^" + release + "$", "--short"));
            if (list.ok() && list.output().isBlank()) {
                return new ReleaseHistory("", 0, 0, 0, "");
            }
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    result.failureMessage("无法查询 " + release + " 的部署历史"));
        }
        String state = "";
        String description = "";
        long latest = 0, deployed = 0, superseded = 0;
        // CLI 的 stderr 与 stdout 合并，跳过 JSON 之前的 Kubernetes 警告。
        JsonNode items;
        try {
            String json = result.output().lines().dropWhile(line -> !line.stripLeading().startsWith("["))
                    .collect(Collectors.joining("\n"));
            items = JSON.readTree(json);
            if (!items.isArray()) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "无法识别 " + release + " 的 Helm 历史记录");
        }
        for (JsonNode item : items) {
            long revision = item.path("revision").asLong(0);
            String status = item.path("status").asString("");
            if (revision > latest) {
                latest = revision;
                state = status;
                description = item.path("description").asString("");
            }
            if ("deployed".equals(status)) {
                deployed = Math.max(deployed, revision);
            }
            if ("superseded".equals(status)) {
                superseded = Math.max(superseded, revision);
            }
        }
        return new ReleaseHistory(state, latest, deployed, superseded, description);
    }

    /** 被中止的安装会留下 pending 状态，下一次 upgrade 前先恢复。 */
    private String recoverPendingRelease(String kubeconfig, String release, String namespace, ReleaseHistory history) {
        String state = history.state();
        if (!state.startsWith("pending-")) {
            return null;
        }
        // 回滚失败时，失败的升级也可能被标成 superseded，优先使用实际部署版。
        long target = history.deployed() > 0 ? history.deployed() : history.superseded();
        if (target == 0) {
            target = history.latest(); // 首装被中止，补完这一版
        }
        List<String> args = new ArrayList<>(List.of("rollback", release, String.valueOf(target),
                "--namespace", namespace));
        args.addAll(SERVER_APPLY);
        HelmResult rollback = exec(kubeconfig, args);
        if (!rollback.ok()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    rollback.failureMessage("release " + release + " 卡在 " + state + "，自动收尾失败（回滚到 rev " + target + "）"));
        }
        log.warn("release {} 处于 {}，已自动回滚到 rev {} 再继续安装", release, state, target);
        return "检测到 " + release + " 卡在 " + state + "，已自动回滚到 rev " + target;
    }

    /** 取 release 实际提交给集群的清单（装后复核用）。 */
    public HelmResult manifest(String kubeconfig, String release, String namespace) {
        // Operator 验收与装后复核需要清单头部的资源，不能按日志长度截留尾部。
        return exec(kubeconfig, List.of("get", "manifest", release, "--namespace", namespace), false);
    }

    /** 普通 Chart 卸载沿用 Helm 默认的钩子等待时间。 */
    public HelmResult uninstall(String kubeconfig, String release, String namespace) {
        return exec(kubeconfig, new ArrayList<>(List.of(
                "uninstall", release, "--namespace", namespace)));
    }

    /**
     * 为声明长时间卸载钩子的组件指定等待时限，给 Helm 留出收尾和回传结果的时间。
     *
     * @param kubeconfig 目标集群的访问配置
     * @param release 由组件声明的发布名
     * @param namespace 目标发布所在命名空间
     * @param hookTimeout Helm 等待钩子的正时长，按整秒传递
     * @return Helm 卸载结果，未取得进程退出码时返回负退出码
     */
    public HelmResult uninstall(String kubeconfig, String release, String namespace, Duration hookTimeout) {
        // 保留部署环境配置的更长进程等待时间，防止本地进程先于集群中的卸载任务超时。
        Duration minimum = hookTimeout.plusMinutes(1);
        Duration limit = timeout.compareTo(minimum) < 0 ? minimum : timeout;
        List<String> args = List.of("uninstall", release, "--namespace", namespace,
                "--timeout", hookTimeout.toSeconds() + "s");
        // 进程等待独立于 Helm 的钩子时限，输出仍按普通卸载规则截断。
        return exec(kubeconfig, args, true, limit);
    }

    /** chart 自带默认 values（上架/表单初始值用）。 */
    public HelmResult showValues(Path chartPath) {
        return pull(new ArrayList<>(List.of("show", "values", chartPath.toString())));
    }

    /** helm pull：不连集群，因此**不附加** {@code --kubeconfig}。 */
    public HelmResult pull(List<String> args) {
        List<String> command = new ArrayList<>();
        if (commandPrefix != null) {
            command.addAll(commandPrefix);
        } else {
            command.add(binary);
        }
        command.addAll(args);
        try {
            return run(command, args);
        } catch (Exception e) {
            log.warn("Helm 拉取或读取 Chart 失败", FailureDiagnostics.diagnostic(e));
            return HelmResult.failed("Helm 执行失败，请检查执行环境");
        }
    }

    // ---------- 内部 ----------

    private HelmResult exec(String kubeconfig, List<String> args) {
        return exec(kubeconfig, args, true);
    }

    /** 完整清单和 Helm 历史 JSON 不能按日志长度截断。 */
    private HelmResult exec(String kubeconfig, List<String> args, boolean truncateOutput) {
        return exec(kubeconfig, args, truncateOutput, timeout);
    }

    private HelmResult exec(String kubeconfig, List<String> args, boolean truncateOutput, Duration limit) {
        Path kubeconfigFile = null;
        // 无论命令结果如何，都清理本次写出的临时 kubeconfig 文件。
        try {
            kubeconfigFile = writeTemp(kubeconfig);
            List<String> command = new ArrayList<>();
            if (commandPrefix != null) {
                command.addAll(commandPrefix);
            } else {
                command.add(binary);
            }
            command.addAll(args);
            command.add("--kubeconfig");
            command.add(kubeconfigFile.toString());
            return run(command, args, truncateOutput, limit);
        } catch (Exception e) {
            log.warn("Helm 命令执行失败", FailureDiagnostics.diagnostic(e));
            return HelmResult.failed("Helm 执行失败，请检查执行环境及集群配置");
        } finally {
            deleteQuietly(kubeconfigFile);
        }
    }

    /** 执行 Helm 子进程，收集输出并处理超时。 */
    private HelmResult run(List<String> command, List<String> logicalArgs) throws IOException, InterruptedException {
        return run(command, logicalArgs, true, timeout);
    }

    /** 执行 Helm 子进程，收集输出并处理超时。 */
    private HelmResult run(List<String> command, List<String> logicalArgs, boolean truncateOutput, Duration limit)
            throws IOException, InterruptedException {
        ProcessBuilder pb = new ProcessBuilder(command);
        // template 和 get manifest 的标准输出均为资源清单，成功时不能混入标准错误中的警告。
        String action = logicalArgs.getFirst();
        boolean manifest = !truncateOutput && ("template".equals(action) || "get".equals(action));
        pb.redirectErrorStream(!manifest);
        pb.environment().putAll(extraEnv);
        Process process = pb.start();
        // 同时排空两个管道，避免子进程被输出缓冲区阻塞。读取失败时不能把半份清单交给发布流程。
        FutureTask<String> stdout = readOutput(process.getInputStream());
        FutureTask<String> stderr = manifest ? readOutput(process.getErrorStream()) : null;
        try {
            if (!process.waitFor(limit.toMillis(), TimeUnit.MILLISECONDS)) {
                return HelmResult.failed("helm 超时（" + limit.toSeconds() + " 秒）");
            }
            int exit = process.exitValue();
            String output = stdout.get(5, TimeUnit.SECONDS);
            String diagnostic = stderr == null ? "" : stderr.get(5, TimeUnit.SECONDS);
            if (exit != 0 && !diagnostic.isEmpty()) {
                output = output + "\n" + diagnostic;
            }
            log.info("helm {} 退出码 {}（{} 字符输出）", logicalArgs.getFirst(), exit, output.length());
            return new HelmResult(exit == 0, exit, truncateOutput || exit != 0 ? truncate(output) : output);
        } catch (ExecutionException | TimeoutException failure) {
            log.warn("Helm 输出读取未完成", FailureDiagnostics.diagnostic(failure));
            return HelmResult.failed("Helm 输出读取未完成");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
    }

    /** 子进程退出后等待完整内容或读取异常，避免读取线程仍在写入时截取结果。 */
    private static FutureTask<String> readOutput(InputStream stream) {
        FutureTask<String> reader = new FutureTask<>(() -> {
            try (stream) {
                return new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            }
        });
        Thread.ofVirtual().name("helm-output").start(reader);
        return reader;
    }

    private Path writeTemp(String kubeconfig) throws IOException {
        Path file = Files.createTempFile(tempDir, "kubeconfig-", ".yaml");
        try {
            // 设置权限和写入内容都发生在路径返回之前，任一步失败都必须清理。
            restrictPermissions(file);
            return Files.writeString(file, kubeconfig, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException failure) {
            deleteQuietly(file);
            throw failure;
        }
    }

    private static void restrictPermissions(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统（Windows 测试机）使用系统默认权限。
        }
    }

    private static void deleteQuietly(Path file) {
        if (file == null) {
            return;
        }
        try {
            Files.deleteIfExists(file);
        } catch (IOException | RuntimeException failure) {
            log.warn("删除临时 kubeconfig 失败，异常类型 {}", failure.getClass().getSimpleName());
        }
    }

    private static String truncate(String output) {
        int max = 64 * 1024;
        return output.length() <= max ? output : output.substring(output.length() - max);
    }
}
