package com.coding.k8sserver.helm;

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

/**
 * 测试用的"假 helm"：把 argv 原样写进 FAKE_HELM_LOG，再按 FAKE_HELM_EXIT 退出。
 *
 * <p>为什么不用 shell 脚本：Windows 上 PATH 里的 {@code bash} 可能是 WSL 的，
 * 它不认 {@code D:/...} 这种路径（实测退出码 127）。用同进程 JVM 启动的小程序，
 * 跨平台且不依赖任何 shell。
 *
 * <p>额外的测试钩子：
 * <ul>
 *   <li>{@code FAKE_HELM_SLEEP_MS} —— 睡眠再退出，用来验证超时真的会 kill 进程；</li>
 *   <li>{@code FAKE_HELM_PERM_LOG} —— 把 {@code --kubeconfig} 文件的权限写进去，
 *       用来断言临时文件是 0600（非 POSIX 文件系统写 {@code n/a}）。</li>
 *   <li>{@code FAKE_HELM_RELEASE_DIR} —— 用测试目录模拟安装前后的历史和各版本清单。</li>
 * </ul>
 */
public final class FakeHelm {

    private FakeHelm() {
    }

    public static void main(String[] args) throws Exception {
        String logPath = System.getenv("FAKE_HELM_LOG");
        // **追加**而不是覆盖：一次 apply 现在会先调 list（收尾 pending）、再 upgrade，
        // 断言「先后顺序」需要看到全部调用
        try (PrintWriter writer = new PrintWriter(Files.newBufferedWriter(Path.of(logPath),
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND))) {
            for (String arg : args) {
                writer.println(arg);
            }
        }
        String permLog = System.getenv("FAKE_HELM_PERM_LOG");
        if (permLog != null) {
            String perms = "n/a";
            String kubeconfig = null;
            for (int i = 0; i + 1 < args.length; i++) {
                if ("--kubeconfig".equals(args[i])) {
                    kubeconfig = args[i + 1];
                }
            }
            if (kubeconfig != null) {
                try {
                    perms = PosixFilePermissions.toString(Files.getPosixFilePermissions(Path.of(kubeconfig)));
                } catch (UnsupportedOperationException e) {
                    perms = "n/a"; // Windows 测试机
                }
            }
            Files.writeString(Path.of(permLog), perms, StandardCharsets.UTF_8);
        }
        int sleepMs = Integer.parseInt(System.getenv().getOrDefault("FAKE_HELM_SLEEP_MS", "0"));
        if (sleepMs > 0) {
            Thread.sleep(sleepMs);
        }

        String releaseDir = System.getenv("FAKE_HELM_RELEASE_DIR");
        if (releaseDir != null) {
            simulateRelease(Path.of(releaseDir), List.of(args));
            return;
        }

        // 模拟 helm template 的 stdout（用来验证 renderFull 不截断、render 截断 64KB）
        String stdoutFile = System.getenv("FAKE_HELM_STDOUT_FILE");
        // 首装查询 history 时 Helm 返回非零，随后 list --short 成功且输出为空。
        if (stdoutFile == null && args.length > 0 && "history".equals(args[0])) {
            System.err.println("Error: release: not found");
            System.exit(1);
        }
        if (System.getenv("FAKE_HELM_WARNING") != null) {
            System.err.println("helm warning");
        }
        if (stdoutFile != null) {
            // 模拟 Helm 的 UTF-8 字节流，避免 Windows 下测试子进程按本地控制台编码重新编码。
            Files.copy(Path.of(stdoutFile), System.out);
            System.out.flush();
        }

        // 模拟 helm pull：按 --destination 生成一个 .tgz（内容来自环境变量），供 ChartFetcher 校验
        String pullContent = System.getenv("FAKE_HELM_PULL_CONTENT");
        if (pullContent != null && args.length > 0 && "pull".equals(args[0])) {
            String destination = null;
            for (int i = 0; i + 1 < args.length; i++) {
                if ("--destination".equals(args[i])) {
                    destination = args[i + 1];
                }
            }
            Path dir = Path.of(destination);
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("fake-chart.tgz"), pullContent, StandardCharsets.UTF_8);
        }

        System.exit(Integer.parseInt(System.getenv().getOrDefault("FAKE_HELM_EXIT", "0")));
    }

    private static void simulateRelease(Path dir, List<String> args) throws IOException {
        Path history = dir.resolve("history.json");
        switch (args.getFirst()) {
            case "history" -> {
                if (Files.notExists(history)) {
                    System.err.println("Error: release: not found");
                    System.exit(1);
                }
                System.out.print(Files.readString(history));
            }
            case "list" -> { /* 首次安装，尚无记录 */ }
            case "upgrade", "rollback" -> {
                // 每次 Helm 调用各自启动 JVM，借文件保留状态，回显本次操作的随机标识。
                Path next = dir.resolve("after-" + args.getFirst() + ".json");
                if (Files.exists(next)) {
                    int flag = args.indexOf("--description");
                    String description = flag < 0 ? "" : args.get(flag + 1);
                    Files.writeString(history, Files.readString(next).replace("@description@", description));
                }
            }
            case "get" -> {
                if (!"manifest".equals(args.get(1)) || !args.contains("--revision")) {
                    throw new IllegalArgumentException("expected get manifest --revision");
                }
                String revision = args.get(args.indexOf("--revision") + 1);
                System.out.print(Files.readString(dir.resolve("manifest-" + revision + ".yaml")));
            }
            default -> throw new IllegalArgumentException("unexpected helm command: " + args.getFirst());
        }
    }
}
