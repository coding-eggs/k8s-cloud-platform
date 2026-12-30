package com.coding.k8sserver.helm;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证通过模拟 Helm 进程检查命令参数、输出及失败处理。 */
class HelmRunnerTest {

    @TempDir
    Path tmp;

    /** 在设置文件权限时失败，外层还未接管路径，临时 kubeconfig 也应被移除。 */
    @Test
    void permissionFailureCleansUpTheTemporaryKubeconfig() throws IOException {
        Path file = Files.createTempFile(tmp, "kubeconfig-", ".yaml");
        HelmRunner helm = runner(tmp.resolve("argv.log"), 0);
        try (MockedStatic<Files> files = Mockito.mockStatic(Files.class)) {
            files.when(() -> Files.createTempFile(tmp, "kubeconfig-", ".yaml")).thenReturn(file);
            files.when(() -> Files.setPosixFilePermissions(Mockito.eq(file), Mockito.anySet()))
                    .thenThrow(new IOException("permission denied"));
            files.when(() -> Files.deleteIfExists(file)).thenCallRealMethod();
            assertThat(helm.renderLocal(tmp, tmp.resolve("values"), "demo").ok()).isFalse();
        }
        assertThat(file).doesNotExist();
    }

    private HelmRunner runner(Path log, int exit) {
        return runner(log, exit, Map.of(), Duration.ofMinutes(15));
    }

    private HelmRunner runner(Path log, int exit, Map<String, String> extraEnv, Duration timeout) {
        // 假 helm 用同 JVM 启动的小程序，不依赖 shell：
        // Windows 上 PATH 里的 bash 可能是 WSL，不认 D:/ 路径（实测退出码 127）
        String java = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String cp = System.getProperty("surefire.test.class.path", System.getProperty("java.class.path"));
        Map<String, String> env = new HashMap<>(extraEnv);
        env.put("FAKE_HELM_LOG", log.toString());
        env.put("FAKE_HELM_EXIT", String.valueOf(exit));
        return new HelmRunner("helm",
                List.of(java, "-cp", cp, "com.coding.k8sserver.helm.FakeHelm"),
                env, tmp, timeout);
    }

    private Path chart() throws Exception {
        Path chart = tmp.resolve("chart");
        Files.createDirectories(chart);
        Files.writeString(chart.resolve("Chart.yaml"), "apiVersion: v2\nname: x\nversion: 1.0.0\n");
        return chart;
    }

    @Test
    void applyUsesInstallUpgradeAndLabelsWithoutUninstallingOnFailure() throws Exception {
        Path log = tmp.resolve("argv.log");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        HelmResult r = runner(log, 0).apply("apiVersion: v1\nkind: Config\n",
                chart(), values, "platform-metrics-server", "kube-system",
                Map.of("platform.coding/managed", "true",
                        "platform.coding/component", "metrics-server",
                        "platform.coding/cluster", "c1"));

        assertThat(r.ok()).isTrue();
        String argv = Files.readString(log);
        // ⭐ 少一个都会导致"看起来成功、实际没装"
        assertThat(argv).contains("history", "list", "--short", "upgrade", "--install");
        assertThat(argv).contains("--create-namespace");
        assertThat(argv).contains("kube-system");
        assertThat(argv).contains("platform-metrics-server");
        // ⭐ 首次安装失败**不能卸载**（2026-10-27 用户定）：Helm 4 的 rollback-on-failure
        //   对 install 就是 uninstall，装到一半的 PVC/Service 会被拆掉，重试还得先删盘。
        //   这里只等就绪，失败后现场留着，再点一次「安装」就是 upgrade。
        assertThat(argv).contains("--wait");
        assertThat(argv).doesNotContain("--rollback-on-failure");
        assertThat(argv).doesNotContain("--atomic");
        // ⭐ 接管手工 release 残留的 CRD：旧 manager 是 helm/Update，新装用 SSA 会报
        //   "Apply failed with 3 conflicts: conflicts with \"helm\""，必须显式 force
        assertThat(Files.readAllLines(log)).containsSequence("--server-side=true", "--force-conflicts");
        assertThat(argv).contains("platform.coding/managed=true");
        assertThat(argv).contains("--timeout");
    }

    @Test
    void pendingReleaseIsRolledBackBeforeUpgrade() throws Exception {
        // 「中止」把 helm 打断后 release 停在 pending-*，之后任何 upgrade 都会被
        // "another operation (install/upgrade/rollback) is in progress" 拦死（2026-10-29 实测）。
        // 现在 apply 会先查一眼状态，pending 就先回滚收尾再升级。
        Path log = tmp.resolve("argv.log");
        Path stdout = tmp.resolve("pending.json");
        Files.writeString(stdout, "[{\"name\":\"platform-metrics-server\",\"namespace\":\"kube-system\","
                + "\"revision\":1,\"status\":\"pending-install\"}]");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        HelmResult r = runner(log, 0, Map.of("FAKE_HELM_STDOUT_FILE", stdout.toString()),
                Duration.ofMinutes(15))
                .apply("apiVersion: v1\nkind: Config\n", chart(), values,
                        "platform-metrics-server", "kube-system", Map.of());

        assertThat(r.ok()).isTrue();
        assertThat(r.output()).contains("pending-install").contains("已自动回滚");
        String argv = Files.readString(log);
        assertThat(argv).contains("rollback").doesNotContain("--all");
        assertThat(argv.substring(0, argv.indexOf("upgrade"))).contains("--server-side=true", "--force-conflicts");
        assertThat(argv.indexOf("rollback")).as("回滚必须在 upgrade 之前")
                .isLessThan(argv.indexOf("upgrade"));
    }

    @Test
    void anAlreadyDeployedReleaseRollsBackOnAFailedUpgrade() throws Exception {
        Path log = tmp.resolve("argv.log");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");
        // 上次升级失败，之前的部署版本仍然可回滚。
        Path listOut = tmp.resolve("list.txt");
        Files.writeString(listOut, """
                Warning: sample Kubernetes warning
                [{"revision":18,"status":"deployed"},{"revision":19,"status":"superseded"},
                 {"revision":20,"status":"failed"}]
                """);

        HelmResult r = runner(log, 0, Map.of("FAKE_HELM_STDOUT_FILE", listOut.toString()),
                Duration.ofMinutes(15))
                .apply("apiVersion: v1\nkind: Config\n", chart(), values,
                        "platform-metrics-server", "kube-system",
                        Map.of("platform.coding/managed", "true"));

        assertThat(r.ok()).isTrue();
        String argv = Files.readString(log);
        // 升级失败要回滚到上一个成功版本（--rollback-on-failure 同时把 wait 默认成 watcher）
        assertThat(argv).contains("--rollback-on-failure");
        assertThat(Files.readAllLines(log)).containsSequence("--server-side=true", "--force-conflicts");
        assertThat(argv).doesNotContain("--wait", "--description", "manifest");
    }

    private HelmResult applyWithPlatformWait(HelmRunner.ComponentWait wait) throws Exception {
        HelmRunner helm = runner(tmp.resolve("argv.log"), 0, Map.of("FAKE_HELM_RELEASE_DIR", tmp.toString()),
                Duration.ofMinutes(1));
        return helm.applyComponent("k", chart(), tmp.resolve("values.yaml"), "platform-kps", "monitor",
                Map.of("platform.coding/component", "prometheus-operator"), wait);
    }

    private void existingRelease(String description) throws Exception {
        // 已部署的是 18，不能回到更新的 superseded 或 failed 版本。
        Files.writeString(tmp.resolve("history.json"), """
                [{"revision":18,"status":"deployed"},{"revision":19,"status":"superseded"},
                 {"revision":20,"status":"failed"}]
                """);
        Files.writeString(tmp.resolve("after-upgrade.json"), """
                [{"revision":18,"status":"superseded"},
                 {"revision":21,"status":"deployed","description":"%s"}]
                """.formatted(description));
    }

    @Test
    void platformWaitKeepsHooksAndReadsTheCompleteNewRevision() throws Exception {
        existingRelease("@description@");
        String manifest = "# " + "x".repeat(100_000) + "\n---\nkind: DaemonSet\n";
        Files.writeString(tmp.resolve("manifest-21.yaml"), manifest);
        HelmResult result = applyWithPlatformWait((actual, limit) -> {
            assertThat(actual).isEqualTo(manifest);
            return new HelmResult(true, 0, "offline: gpu-node1");
        });
        assertThat(result.ok()).isTrue();
        assertThat(result.output()).contains("gpu-node1").doesNotContain("kind: DaemonSet");
        List<String> args = Files.readAllLines(tmp.resolve("argv.log"));
        assertThat(args).contains("--wait=hookOnly", "--description")
                .containsSequence("--server-side=true", "--force-conflicts")
                .containsSequence("get", "manifest", "platform-kps", "--namespace", "monitor", "--revision", "21")
                .doesNotContain("--rollback-on-failure", "--wait", "--no-hooks", "rollback", "uninstall");
        assertThat(args.get(args.indexOf("--description") + 1)).isNotBlank();
    }

    @Test
    void failedCheckRollsBackToPreviouslyDeployedRevisionAndChecksTheRollbackManifest() throws Exception {
        existingRelease("@description@");
        Files.writeString(tmp.resolve("manifest-21.yaml"), "new");
        Files.writeString(tmp.resolve("manifest-22.yaml"), "restored");
        List<String> checks = new ArrayList<>();
        HelmResult result = applyWithPlatformWait((manifest, limit) -> {
            checks.add(manifest);
            return manifest.equals("new") ? new HelmResult(false, 1, "node1 failed")
                    : new HelmResult(true, 0, "previous ready");
        });
        assertThat(checks).containsExactly("new", "restored");
        assertThat(result.ok()).isFalse();
        assertThat(result.output()).contains("node1 failed", "18", "previous ready");
        assertThat(result.failureMessage("安装失败")).contains("已回滚", "18")
                .doesNotContain("node1 failed", "previous ready");
        List<String> args = Files.readAllLines(tmp.resolve("argv.log"));
        assertThat(args).containsSubsequence("upgrade", "--wait=hookOnly", "get", "manifest", "--revision", "21",
                        "history", "rollback", "platform-kps", "18", "--namespace", "monitor", "--wait=hookOnly",
                        "--server-side=true", "--force-conflicts", "get", "manifest", "--revision", "22")
                .doesNotContain("--rollback-on-failure", "uninstall");
    }

    @Test
    void matchingRevisionWithAnotherOperationDescriptionMustNotBeRolledBack() throws Exception {
        existingRelease("someone-else");
        Files.writeString(tmp.resolve("manifest-21.yaml"), "other");
        HelmResult result = applyWithPlatformWait((manifest, limit) -> new HelmResult(false, 1, "not ready"));
        assertThat(result.ok()).isFalse();
        assertThat(result.output()).contains("not ready", "跳过回滚");
        assertThat(result.failureMessage("安装失败")).contains("跳过回滚").doesNotContain("not ready");
        assertThat(Files.readAllLines(tmp.resolve("argv.log"))).containsSubsequence("upgrade", "history")
                .doesNotContain("rollback", "uninstall");
    }

    @Test
    void firstInstallCheckFailureLeavesResourcesAndDoesNotExposeManifest() throws Exception {
        Files.writeString(tmp.resolve("manifest-1.yaml"), "private-manifest-content");
        HelmResult result = applyWithPlatformWait((manifest, limit) -> {
            throw new IllegalArgumentException("parse failed " + manifest);
        });
        assertThat(result.ok()).isFalse();
        assertThat(result.output()).contains("无法核验").doesNotContain("private-manifest-content");
        assertThat(Files.readAllLines(tmp.resolve("argv.log")))
                .containsSubsequence("history", "list", "upgrade", "--wait=hookOnly", "get", "manifest", "--revision", "1")
                .doesNotContain("--rollback-on-failure", "rollback", "uninstall");
    }

    @Test
    void failedFirstAttemptStillNeedsBootstrapAndMustNotUninstallOnRetry() throws Exception {
        Path log = tmp.resolve("argv.log");
        Path history = tmp.resolve("failed.json");
        Files.writeString(history, "[{\"revision\":1,\"status\":\"failed\"}]");
        HelmRunner helm = runner(log, 0, Map.of("FAKE_HELM_STDOUT_FILE", history.toString()), Duration.ofMinutes(1));
        assertThat(helm.hasSuccessfulRevision("k", "op", "ns")).isFalse();
        helm.apply("k", chart(), tmp.resolve("values.yaml"), "op", "ns", Map.of());
        assertThat(Files.readAllLines(log)).contains("--wait").doesNotContain("--rollback-on-failure");
    }

    @Test
    void interruptedRollbackPrefersDeployedRevisionOverNewerSupersededRevision() throws Exception {
        Path log = tmp.resolve("argv.log");
        Path history = tmp.resolve("history.json");
        Files.writeString(history, """
                [{"revision":17,"status":"pending-rollback"},{"revision":16,"status":"superseded"},
                 {"revision":15,"status":"deployed"}]
                """);
        HelmRunner helm = runner(log, 0, Map.of("FAKE_HELM_STDOUT_FILE", history.toString()), Duration.ofMinutes(1));
        HelmResult result = helm.apply("k", chart(), tmp.resolve("values.yaml"), "platform-kps", "monitor", Map.of());
        assertThat(result.ok()).isTrue();
        assertThat(Files.readAllLines(log)).containsSequence("rollback", "platform-kps", "15",
                "--namespace", "monitor", "--server-side=true", "--force-conflicts");
    }

    @Test
    void serverDryRunIsAvailableButNotAFailureGate() throws Exception {
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        HelmResult r = runner(tmp.resolve("argv.log"), 0)
                .dryRunServer("k", chart(), values, "platform-metrics-server", "kube-system");

        assertThat(r.ok()).isTrue();
        assertThat(Files.readAllLines(tmp.resolve("argv.log")))
                .containsSequence("--dry-run=server", "--server-side=true", "--force-conflicts");
    }

    @Test
    void templateIsTheHardPrecheck() throws Exception {
        Path log = tmp.resolve("argv.log");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        runner(log, 0).render("k", chart(), values, "kube-system");

        assertThat(Files.readString(log)).contains("template");
    }

    @Test
    void aNonZeroExitIsReportedNotThrown() throws Exception {
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        HelmResult r = runner(tmp.resolve("argv.log"), 3).render("k", chart(), values, "kube-system");

        assertThat(r.ok()).isFalse();
        assertThat(r.exitCode()).isEqualTo(3);
    }

    @Test
    void aHungHelmIsKilledByTheTimeout() throws Exception {
        // ⭐ 评审发现：读输出若在 waitFor 之前，超时形同虚设。假 helm 睡 5s，超时 300ms。
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");
        long start = System.currentTimeMillis();

        HelmResult r = runner(tmp.resolve("argv.log"), 0,
                Map.of("FAKE_HELM_SLEEP_MS", "5000"), Duration.ofMillis(300))
                .render("k", chart(), values, "kube-system");

        long elapsed = System.currentTimeMillis() - start;
        assertThat(r.ok()).isFalse();
        assertThat(r.output()).contains("超时");
        assertThat(elapsed).as("必须在超时附近返回，而不是等 helm 自己结束").isLessThan(4000);
    }

    @Test
    void theTemporaryKubeconfigIsOwnerOnly() throws Exception {
        Path permLog = tmp.resolve("perm.log");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        runner(tmp.resolve("argv.log"), 0, Map.of("FAKE_HELM_PERM_LOG", permLog.toString()), Duration.ofMinutes(15))
                .render("apiVersion: v1\nkind: Config\n", chart(), values, "kube-system");

        // POSIX 上必须是 rw-------；Windows 测试机上是 n/a（无法设 POSIX 权限，生产镜像是 Linux）
        assertThat(Files.readString(permLog)).isIn("rw-------", "n/a");
    }

    @Test
    void renderLocalPreservesAllObjectsAndLimitsFailedOutput() throws Exception {
        Path log = tmp.resolve("argv.log");
        Path output = tmp.resolve("manifest.yaml");
        Path values = Files.writeString(tmp.resolve("values.yaml"), "{}\n");
        Path chartDir = chart();
        HelmRunner runner = runner(log, 0, Map.of("FAKE_HELM_STDOUT_FILE", output.toString()), Duration.ofMinutes(1));

        String last = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: last}\n";
        Files.writeString(output, last);
        HelmResult small = runner.renderLocal(chartDir, values, "demo");
        assertThat(small.ok()).isTrue();
        assertThat(small.output()).isEqualTo(last);
        assertThat(Files.readAllLines(log)).containsSubsequence("template", "--namespace", "demo", "--kubeconfig");

        // 第一个对象超过日志限长时，后续对象和多字节内容也必须原样保留。
        int limit = 64 * 1024;
        String first = "apiVersion: v1\nkind: ConfigMap\nmetadata: {name: first}\ndata:\n  body: " + "x".repeat(limit);
        String manifest = first + "中文配置\n---\n" + last;
        Files.writeString(output, manifest);
        HelmResult large = runner.renderLocal(chartDir, values, "demo");
        assertThat(large.ok()).isTrue();
        assertThat(large.output()).isEqualTo(manifest);
        HelmRunner failed = runner(log, 1, Map.of("FAKE_HELM_STDOUT_FILE", output.toString()), Duration.ofSeconds(10));
        HelmResult error = failed.renderLocal(chartDir, values, "demo");
        assertThat(error.ok()).isFalse();
        assertThat(error.output()).hasSize(limit).endsWith(last);
    }

    /** Helm 成功时警告只属于诊断信息，不能混入待解析清单。 */
    @Test
    void warningsDoNotBecomeManifestDocuments() throws Exception {
        Path output = Files.writeString(tmp.resolve("out.yaml"), "kind: Service\n");
        HelmRunner runner = runner(tmp.resolve("argv.log"), 0, Map.of(
                "FAKE_HELM_STDOUT_FILE", output.toString(), "FAKE_HELM_WARNING", "yes"), Duration.ofSeconds(10));
        HelmResult result = runner.renderLocal(chart(), Files.writeString(tmp.resolve("v.yaml"), "{}"), "demo");
        assertThat(result.ok()).isTrue();
        assertThat(result.output()).isEqualTo("kind: Service\n");
    }

    /** 获取实际发布清单时，不能丢掉大配置前面的 Operator，也不能混入标准错误。 */
    @Test
    void getManifestPreservesTheFirstWorkloadAndSeparatesWarnings() throws IOException {
        Path output = tmp.resolve("release.yaml");
        String head = "kind: Deployment\nmetadata: {name: controller}\n";
        String release = head + "---\nkind: ConfigMap\nmetadata: {name: config}\ndata:\n  text: "
                + "x".repeat(70_000) + "\n---\nkind: StatefulSet\nmetadata: {name: helper}\n";
        Files.writeString(output, release);
        Map<String, String> env = Map.of("FAKE_HELM_STDOUT_FILE", output.toString(), "FAKE_HELM_WARNING", "yes");
        HelmRunner helm = runner(tmp.resolve("argv.log"), 0, env, Duration.ofSeconds(10));
        HelmResult result = helm.manifest("kc", "operator", "system");

        assertThat(result.ok()).isTrue();
        assertThat(result.output()).hasSize(release.length()).startsWith(head).isEqualTo(release);
        Files.writeString(output, head);
        assertThat(helm.manifest("kc", "operator", "system").output()).isEqualTo(head);
        Files.writeString(output, release);
        HelmResult failed = runner(tmp.resolve("argv.log"), 1, env, Duration.ofSeconds(10))
                .manifest("kc", "operator", "system");
        assertThat(failed.ok()).isFalse();
        assertThat(failed.output()).hasSize(64 * 1024).contains("helm warning");
        assertThat(failed.failureMessage("预检失败")).contains("预检失败").doesNotContain("helm warning");
    }

    @Test
    void renderFullKeepsManifestsLargerThanTheLogTruncationLimit() throws Exception {
        // server-side apply 的清单必须完整：render() 为日志截到 64KB，
        // 用它去 apply 会静默少装对象（Calico CRD chart 渲染出来 3.5MB）
        Path log = tmp.resolve("argv.log");
        Path big = tmp.resolve("big.yaml");
        Files.writeString(big, "x".repeat(200_000));
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "{}\n");
        HelmRunner runner = runner(log, 0, Map.of("FAKE_HELM_STDOUT_FILE", big.toString()),
                Duration.ofMinutes(15));

        HelmResult full = runner.renderFull("apiVersion: v1\nkind: Config\n", chart(), values, "tigera-operator");
        HelmResult truncated = runner.render("apiVersion: v1\nkind: Config\n", chart(), values, "tigera-operator");

        assertThat(full.output()).hasSize(200_000);
        assertThat(truncated.output()).hasSize(64 * 1024);
    }

    @Test
    void renderFullPassesTheClustersKubeVersionAndServedApiVersions() throws Exception {
        // 不带这两个参数时 helm 用自带默认 capabilities（≈1.35），
        // MutatingAdmissionPolicy 会渲染成 1.36+ 已不提供的 v1beta1
        Path log = tmp.resolve("argv.log");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "{}\n");

        runner(log, 0).renderFull("apiVersion: v1\nkind: Config\n", chart(), values, "tigera-operator",
                "1.37", List.of("admissionregistration.k8s.io/v1/MutatingAdmissionPolicy"));

        String argv = Files.readString(log);
        assertThat(argv).contains("--kube-version").contains("1.37");
        assertThat(argv).contains("--api-versions")
                .contains("admissionregistration.k8s.io/v1/MutatingAdmissionPolicy");
    }

    @Test
    void theTemporaryKubeconfigIsRemovedEvenOnFailure() throws Exception {
        // 通过把 FAKE_HELM_LOG 指到不可写路径制造失败，断言 temp 文件仍被删
        Path bad = tmp.resolve("no-such-dir/argv.log");
        Path values = tmp.resolve("values.yaml");
        Files.writeString(values, "replicas: 1\n");

        runner(bad, 1).render("apiVersion: v1\n", chart(), values, "kube-system");

        try (Stream<Path> stream = Files.list(tmp)) {
            assertThat(stream.filter(p -> p.getFileName().toString().startsWith("kubeconfig-")))
                    .as("临时 kubeconfig 必须清理").isEmpty();
        }
    }

    /** 普通 Chart 卸载仍使用原有参数，不继承组件专用的卸载超时。 */
    @Test
    void regularChartKeepsItsOriginalUninstallArguments() throws Exception {
        Path log = tmp.resolve("uninstall.log");
        HelmResult result = runner(log, 0).uninstall("test-config", "demo", "demo-ns");
        assertThat(result.ok()).isTrue();
        assertThat(Files.readAllLines(log)).startsWith("uninstall", "demo", "--namespace", "demo-ns", "--kubeconfig")
                .doesNotContain("--timeout", "--no-hooks");
    }

    /** 进程无法启动也要清理配置文件，失败结果和日志不能携带可执行文件路径及参数。 */
    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void processStartFailureDoesNotExposeCommandOrFilesystem(CapturedOutput output) throws IOException {
        HelmRunner helm = new HelmRunner(tmp.resolve("private-binary").toString(), null, Map.of(), tmp,
                Duration.ofSeconds(1));
        HelmResult pull = helm.pull(List.of("pull", "--password", "private-password"));
        HelmResult release = helm.uninstall("private-config", "demo", "demo");
        for (HelmResult failed : List.of(pull, release)) {
            assertThat(failed.ok()).isFalse();
            assertThat(failed.exitCode()).isEqualTo(-1);
            assertThat(failed.output()).contains("失败").doesNotContain("private-");
        }
        assertThat(output.getAll()).doesNotContain("private-");
        try (Stream<Path> files = Files.list(tmp)) {
            assertThat(files).isEmpty();
        }
    }
}
