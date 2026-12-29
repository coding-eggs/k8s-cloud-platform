package com.coding.k8score.pipeline.nodes;

import com.coding.common.models.pipeline.MavenBuildParameters;
import com.coding.k8score.pipeline.NodeContext;
import com.coding.k8score.pipeline.NodeField;
import io.fabric8.kubernetes.api.model.EnvVar;
import com.coding.k8score.pipeline.PipelineBaseImages;
import com.coding.k8score.pipeline.NodeSchema;
import com.coding.k8score.pipeline.PipelineNode;
import com.coding.k8score.pipeline.RenderedStep;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Java / Maven 构建。**依赖缓存默认开着** —— 这正是它相对「命令」节点的价值：
 * 用户不需要知道 {@code /cache} 的存在，第二次构建就不必再下一遍 jar
 * （缓存卷的来源见 {@code PipelineRunOperations}：长期 PVC，拿不到就退化成空目录）。
 *
 * <p>默认镜像 {@code maven:3.9-eclipse-temurin-21} 由 kubelet 拉取（走节点的镜像源），
 * 所以内网/离线集群只要能拉到它就不必改成自己的 Harbor；要改就在「镜像」里填。
 */
@Component
public class JavaBuildNode implements PipelineNode {

    private static final String DEFAULT_IMAGE = PipelineBaseImages.MAVEN;
    private static final String DEFAULT_COMMAND = "mvn -B -DskipTests package";

    /** 返回画布用于标识节点类型的编码。 */
    @Override
    public String type() {
        return "java";
    }

    /** 提供节点在画布上的展示名称。 */
    @Override
    public String label() {
        return "Java 构建";
    }

    /** 提供节点用途说明。 */
    @Override
    public String description() {
        return "Maven 构建，依赖缓存在共享卷里跨运行复用";
    }

    /** 指定画布节点使用的图标。 */
    @Override
    public String icon() {
        return "Coffee";
    }

    /** 指定节点在画布上的强调色。 */
    @Override
    public String accent() {
        return "warning";
    }

    /** 列出节点摘要中显示的字段。 */
    @Override
    public List<String> summaryFields() {
        return List.of("command");
    }

    /** 定义节点配置表单的字段和选项。 */
    @Override
    public NodeSchema formSchema() {
        return BuildStep.schema(DEFAULT_IMAGE, DEFAULT_COMMAND, "构建命令",
                "写完整的 Maven 命令，开头的 mvn 不能省。例：\n"
                        + "  mvn -B -DskipTests package（打 jar，跳过测试）\n"
                        + "  mvn -B clean verify（跑完整校验）\n"
                        + "运行时参数示例：mvn -B -P${MAVEN_PROFILE} -DskipTests=${SKIP_TESTS} package。\n"
                        + "自定义脚本原样执行，只开放显式引用的变量。",
                List.of(NodeField.advancedText("mavenProfile", "默认 Maven Profile",
                                "多个用英文逗号分隔。命令引用了 ${MAVEN_PROFILE} 时，必须在此处或运行时提供。"),
                        new NodeField("skipTests", "默认跳过测试", NodeField.FieldType.SELECT,
                                false, null, "默认命令跳过测试，自定义命令中的 ${SKIP_TESTS} 默认是 false。",
                                "", List.of(new NodeField.Option("", "跟随命令默认值"),
                                        new NodeField.Option("true", "跳过测试"),
                                        new NodeField.Option("false", "不跳过测试")), true)));
    }

    /** 将节点配置渲染为流水线执行片段。 */
    @Override
    public RenderedStep render(NodeContext ctx) {
        String command = ctx.value("command");
        String profile = ctx.value("mavenProfile");
        String skip = ctx.value("skipTests");
        List<EnvVar> env = new ArrayList<>();
        // 仅在命令允许传入 Maven 配置时校验并注入所选 Profile。
        if (MavenBuildParameters.allowsProfile(command) && !profile.isEmpty()) {
            MavenBuildParameters.validateProfile(profile);
            env.add(BuildStep.env("MAVEN_PROFILE", profile));
        }
        String defaultCommand = DEFAULT_COMMAND;
        // 默认命令仅在明确选择不跳过时执行测试，已选 Profile 通过环境变量引用。
        if (command.isEmpty()) {
            defaultCommand = "mvn -B" + ("false".equals(skip) ? "" : " -DskipTests")
                    + (profile.isEmpty() ? "" : " -P\"${MAVEN_PROFILE}\"") + " package";
        } else if (MavenBuildParameters.allowsSkipTests(command)) {
            // 自定义命令允许接收测试开关时只提供变量，不改写用户命令。
            env.add(BuildStep.env("SKIP_TESTS", Boolean.toString("true".equals(skip))));
        }
        // 与其他构建节点共用镜像、工作区和缓存处理，显式命令优先于这里生成的默认命令。
        return BuildStep.render(ctx, DEFAULT_IMAGE, defaultCommand, env);
    }
}
