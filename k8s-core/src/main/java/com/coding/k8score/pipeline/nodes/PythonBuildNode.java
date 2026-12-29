package com.coding.k8score.pipeline.nodes;

import com.coding.k8score.pipeline.NodeContext;
import com.coding.k8score.pipeline.PipelineBaseImages;
import com.coding.k8score.pipeline.NodeField;
import com.coding.k8score.pipeline.NodeSchema;
import com.coding.k8score.pipeline.PipelineNode;
import com.coding.k8score.pipeline.RenderedStep;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Python 构建。依赖缓存默认开着（{@code PIP_CACHE_DIR=/cache/pip} —— 缓存的是下载下来的包，
 * 不是装好的环境，所以每个运行的虚拟环境仍然是干净的）。
 *
 * <p>⚠️ 安装是**装进容器**、不落共享卷：要是把 site-packages 也指到 {@code /cache}，
 * 两条流水线并发时会互相踩环境。要可复现的环境，正经做法是在这里跑
 * {@code pip install -r requirements.txt}（或 poetry）之后再做构建/打包。
 */
@Component
public class PythonBuildNode implements PipelineNode {

    private static final String DEFAULT_IMAGE = PipelineBaseImages.PYTHON;
    private static final String DEFAULT_COMMAND = "pip install -r requirements.txt";

    /** 返回画布用于标识节点类型的编码。 */
    @Override
    public String type() {
        return "python";
    }

    /** 提供节点在画布上的展示名称。 */
    @Override
    public String label() {
        return "Python 构建";
    }

    /** 提供节点用途说明。 */
    @Override
    public String description() {
        return "装依赖并构建，下载缓存跨运行复用";
    }

    /** 指定画布节点使用的图标。 */
    @Override
    public String icon() {
        return "DataLine";
    }

    /** 指定节点在画布上的强调色。 */
    @Override
    public String accent() {
        return "success";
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
                "例：\n"
                        + "  pip install -r requirements.txt\n"
                        + "  pip install -r requirements.txt && python -m build\n"
                        + "  用 poetry 时：pip install poetry && poetry install --no-interaction",
                List.of(NodeField.advancedText("indexUrl", "pip 源（高级）",
                        "留空 = 官方 PyPI（实测从 Pod 里可达）。内网有 devpi / Nexus 就填它的 simple 地址。")));
    }

    /** 将节点配置渲染为流水线执行片段。 */
    @Override
    public RenderedStep render(NodeContext ctx) {
        String indexUrl = ctx.value("indexUrl");
        // 仅在指定包索引时注入 PIP_INDEX_URL，留空时沿用构建环境自身的配置。
        return BuildStep.render(ctx, DEFAULT_IMAGE, DEFAULT_COMMAND,
                indexUrl.isEmpty() ? List.of() : List.of(BuildStep.env("PIP_INDEX_URL", indexUrl)));
    }
}
