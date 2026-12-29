package com.coding.k8score.pipeline.nodes;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.common.models.pipeline.PipelineGitCommit;
import com.coding.k8score.pipeline.NodeContext;
import com.coding.k8score.pipeline.NodeField;
import com.coding.k8score.pipeline.NodeSchema;
import com.coding.k8score.pipeline.PipelineBaseImages;
import com.coding.k8score.pipeline.PipelineCredentialFile;
import com.coding.k8score.pipeline.PipelineNode;
import com.coding.k8score.pipeline.PipelineRenderer;
import com.coding.k8score.pipeline.ProxyEnv;
import com.coding.k8score.pipeline.RenderedStep;
import com.coding.k8score.pipeline.RenderedStep.WorkspaceRef;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.tekton.v1.Step;
import io.fabric8.tekton.v1.TaskResult;
import io.fabric8.tekton.v1.TaskResultBuilder;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * 将源码克隆到共享工作区，声明实际检出提交的归档结果。
 * 需要连接时声明凭据工作区，具体的 Secret 由运行创建流程绑定。
 */
@Component
public class GitCloneNode implements PipelineNode {

    /**
     * 隐式共享 workspace 的挂载点。
     *
     * <p>⚠️ 这个路径**不是 Tekton 的默认值** —— 默认值是 {@code /workspace/<workspace 名>}
     * （旁边还站着 Tekton 自己的 {@code /workspace} 空目录）。是 {@code PipelineRenderer}
     * 在 task 的 workspace 声明里**显式**写了 {@code mountPath}，才让本节点的工作目录成立。
     * 改这里必须同时改那个常量，否则节点写的东西会落到一个没人共享的地方（2026-10-15 真撞到）。
     */
    static final String WS = "/workspace";

    /** 返回画布用于标识节点类型的编码。 */
    @Override
    public String type() {
        return "git";
    }

    /** 提供节点在画布上的展示名称。 */
    @Override
    public String label() {
        return "git 克隆";
    }

    /** 提供节点用途说明。 */
    @Override
    public String description() {
        return "把仓库拉进所有节点共用的工作区";
    }

    /** 指定画布节点使用的图标。 */
    @Override
    public String icon() {
        return "FolderOpened";
    }

    /** 指定节点在画布上的强调色。 */
    @Override
    public String accent() {
        return "success";
    }

    /** 列出节点摘要中显示的字段。 */
    @Override
    public List<String> summaryFields() {
        return List.of("repo", "revision");
    }

    /** 定义节点配置表单的字段和选项。 */
    @Override
    public NodeSchema formSchema() {
        // ⚠️ connectionId 的 key 名是**跨模块契约**：platform-api 会照它扫画布、
        // 逐条问「这条连接被授权了吗」（spec §5.3、Review Focus #4）。
        // 改名要同时改 PipelineRunService.CONNECTION_KEYS 与那条护栏测试。
        return new NodeSchema(List.of(
                NodeField.text("connectionId", "git 连接（只列出被授权可用的）", false,
                        "留空 = 匿名拉取，只适用于公开仓库。\n"
                                + "私有仓库要选一条已勾「允许在流水线里使用」的连接（在凭据页勾）。\n"
                                + "凭据只以文件形式挂进构建容器，不会出现在流水线定义与预览里。"),
                NodeField.text("repo", "仓库地址", true,
                        "HTTP(S) 克隆地址。\n例：https://gitlab.example.com/group/repo.git"),
                NodeField.text("revision", "分支 / 标签", false,
                        "留空 = 仓库默认分支。只认分支与标签（浅克隆 --depth 1），"
                                + "填 commit sha 会报 Remote branch not found。\n例：main、v1.2.0"),
                NodeField.text("dir", "目标目录（相对 workspace）", false,
                        "克隆到共享 workspace 的哪个子目录；留空 = 直接放进根目录。\n"
                                + "例：留空 → /workspace 下就是仓库内容；填 src → /workspace/src"
                                + "（下游节点的工作目录与构建上下文记得跟着写 src）"),
                NodeField.advancedText("proxy", "HTTP 代理（高级）",
                        "只在「这个集群出不去」时才填；留空 = 直连。\n"
                                + "例：http://192.168.85.1:7890\n"
                                + "写进 step 的环境变量，所以同一步里别的下载器也一起走它；\n"
                                + "集群内网地址（.svc、内网网段）自动直连，不绕代理。\n"
                                + "⚠️ 不支持带账号密码的代理 —— 那属于凭据，要单独建凭据，别写在这里"),
                BuildStep.memoryField()));
    }

    /** 将节点配置渲染为流水线执行片段。 */
    @Override
    public RenderedStep render(NodeContext ctx) {
        String repo = ctx.value("repo");
        String revision = ctx.value("revision");
        String dir = ctx.value("dir").isEmpty() ? "." : ctx.value("dir");
        String connectionId = ctx.value("connectionId");
        // 只有指定了连接才要求能够解析，未指定连接时不挂载 Git 凭据。
        PipelineConnectionRef connection = ctx.connection(connectionId);
        if (!connectionId.isEmpty() && connection == null) {
            throw new CloudPlatformException(EnumResponseType.PIPELINE_INVALID, "Git 连接不存在或未授权");
        }
        // 预览时也只有明确匿名才跳过认证，BASIC 预览不需要读取真实密钥。
        boolean useCredentials = connection != null && !connection.anonymous();

        StringBuilder script = new StringBuilder("set -e\n");
        if (useCredentials) {
            // ⚠️ 凭据**只以文件形式挂进来**（platform-api 解密后交给 k8s-server 建 Secret），
            // 绝不写进脚本：那会让凭据进 PipelineRun 的 spec，而预览页把渲染结果原样给用户看。
            script.append("cp ").append(PipelineRenderer.CREDS_MOUNT).append("/git-credentials \"$HOME/.netrc\"\n");
            script.append("chmod 600 \"$HOME/.netrc\"\n");
        }
        script.append("git clone --depth 1 ");
        if (!revision.isEmpty()) {
            script.append("--branch ").append(shellQuote(revision)).append(' ');
        }
        script.append(shellQuote(repo)).append(' ').append(shellQuote(dir)).append('\n');
        // 钉住的提交（「先看后跑」的执行契约）：克隆后核对 HEAD，不一致就取该 sha 并 checkout。
        // ⚠️ 取不到就**失败**，绝不悄悄换成仓库当前的 tip —— 那会让预览看到的和产物不是同一个提交。
        // ⚠️ 全程**不用命令替换**：这一版 Tekton 不会把 `$$(` 还原成 `$(`（2026-10-16 真跑撞到，
        //    见 ImagePushNode 那条注释），而裸 `$(` 会被 Tekton 当成它自己的变量。所以用
        //    「rev-parse 写文件 + read 进普通变量」—— `$VAR` 这种写法 Tekton 从来不碰。
        String pin = ctx.pin();
        if (!pin.isEmpty()) {
            String headFile = "/tmp/.git-head";
            // 先把实际检出的完整提交号写入临时文件，后面的比较无需使用命令替换。
            script.append("git -C ").append(shellQuote(dir)).append(" rev-parse HEAD > ")
                  .append(shellQuote(headFile)).append('\n');
            script.append("read -r head < ").append(shellQuote(headFile)).append('\n');
            script.append("if [ \"$head\" != ").append(shellQuote(pin)).append(" ]; then\n");
            // 分支已前移时按锁定的提交号重新拉取，取不到该提交就终止构建。
            script.append("  git -C ").append(shellQuote(dir)).append(" fetch --depth 1 origin ")
                  .append(shellQuote(pin))
                  .append(" || { echo \"本次运行钉住的提交 ").append(pin)
                  .append(" 已不可获取（远端可能已前进或清理），请重新预览后再运行\"; exit 1; }\n");
            // 以分离 HEAD 的方式切换到目标提交，后续归档和镜像标签均基于实际检出结果。
            script.append("  git -C ").append(shellQuote(dir)).append(" checkout --detach ")
                  .append(shellQuote(pin)).append('\n');
            script.append("fi\n");
        }
        // 实际构建的 commit **永远出现在日志里**（不依赖 Tekton results；预览核对与排障都靠这行）
        script.append("git -C ").append(shellQuote(dir)).append(" log -1 --format='commit: %H %<(96,trunc)%s'\n");
        // 完整正文只经过管道，不进入脚本或日志。先限字节再编码，避免 JSON 转义使结果超限。
        script.append("git -C ").append(shellQuote(dir))
              .append(" log -1 --encoding=UTF-8 --pretty=format:'%H%n%B' | head -c ")
              .append(PipelineGitCommit.CAPTURE_BYTES)
              .append(" | base64 | tr -d '\\n' > \"$GIT_COMMIT_RESULT\" || true\n");
        // 把实际检出的短 SHA 直接写入共享文件，下游镜像节点用它生成标签。
        script.append("git -C ").append(shellQuote(dir))
              .append(" rev-parse --short HEAD > ").append(shellQuote(GIT_SHA_FILE)).append('\n');

        Step step = new Step();
        step.setName("clone");
        step.setImage(PipelineBaseImages.GIT);
        step.setWorkingDir(WS);
        step.setScript(script.toString());
        // 资源上限：留空 = 一个字都不写（集群默认照旧生效）
        step.setComputeResources(BuildStep.resources(ctx.value("memory")));
        // 代理（留空 = 直连，一个变量都不加）—— GitHub 的 pack 下载实测会在 10MiB 处卡死，
        // 真出不去时这一步就是"能不能拉代码"的分界线
        List<EnvVar> env = new ArrayList<>(ProxyEnv.of(ctx.value("proxy")));
        // 由 Tekton 将任务结果的路径传给归档脚本，避免脚本依赖固定的结果目录。
        env.add(new EnvVar("GIT_COMMIT_RESULT", "$(results." + PipelineGitCommit.RESULT_NAME + ".path)", null));
        step.setEnv(env);

        // 仅为需要认证的连接声明凭据文件挂载，匿名克隆不依赖凭据工作区。
        List<WorkspaceRef> workspaces = useCredentials
                ? List.of(PipelineCredentialFile.GIT.workspace(connection)) : List.of();
        // 无论是否挂载凭据，脚本都通过 GIT_COMMIT_RESULT 写入实际检出的提交。
        TaskResult commit = new TaskResultBuilder().withName(PipelineGitCommit.RESULT_NAME).withType("string").build();
        return new RenderedStep(List.of(step), workspaces, List.of(commit));
    }

    /** 克隆出来的短 sha 落在这里，给下游（打镜像节点）拼 tag 用。 */
    static final String GIT_SHA_FILE = WS + "/.git-sha";

    /** 只加单引号并把内部的单引号转义 —— 不引入完整 shell 解析，够用且可预测。 */
    static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }
}
