package com.coding.k8score.pipeline;

import com.coding.common.models.pipeline.PipelineConnectionRef;
import io.fabric8.kubernetes.client.utils.Serialization;
import io.fabric8.tekton.v1.PipelineSpec;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 提供节点元数据及画布渲染入口。API 传入画布和连接引用，由执行端生成 Tekton 规格或 YAML，渲染过程不访问集群。
 *
 * <p>⚠️ {@link #WORKSPACE} 是**隐式共享 workspace**的名字，用户不感知（spec §3.3）：
 * 平台把它注入到所有节点，节点里的工作目录都相对它。
 */
@Component
@RequiredArgsConstructor
public class PipelineCanvasOperations {

    /** 隐式共享 workspace 的名字。**用户不感知** —— 平台注入到所有节点（spec §3.3）。 */
    public static final String WORKSPACE = "ws";

    private final PipelineNodeRegistry nodes;
    private final PipelineRenderer renderer;

    /** 前端渲染属性面板用。**这是「加一个节点不用改前端」的落点。** */
    public List<PipelineNodeTypeView> nodeTypes() {
        return nodes.all().stream()
                .sorted(Comparator.comparing(PipelineNode::type))
                .map(n -> new PipelineNodeTypeView(n.type(), n.label(), n.description(),
                        n.formSchema().fields(), BuildPreset.all(),
                        n.icon(), n.accent(), n.summaryFields()))
                .toList();
    }

    /**
     * 画布 JSON → {@code PipelineSpec}。
     *
     * <p>⚠️ 它是**保存时的校验入口**：带环、未知节点类型都会在这里抛业务异常，
     * 于是「保存时就拒掉带环的画布」不需要在 platform-api 里再写一遍规则。
     */
    public PipelineSpec render(String canvasJson) {
        // 不带连接时仍走同一套画布校验，依赖仓库连接的镜像节点无法在此解析推送地址。
        return renderer.render(PipelineCanvas.fromJson(canvasJson), WORKSPACE);
    }

    /**
     * 使用本次可用的连接渲染画布。预览和保存校验需要地址、项目与认证方式等信息，
     * 以便解析镜像目标和声明凭据挂载，无需提供明文凭据。
     */
    public PipelineSpec render(String canvasJson, Map<String, PipelineConnectionRef> connections) {
        return render(canvasJson, connections, Map.of());
    }

    /**
     * 渲染，额外带上**本次运行钉住的 commit**（画布节点 id → sha）。只有创建运行那条路径会带。
     *
     * <p>它不改任何结构规则，只是原样传进 {@code NodeContext} —— 怎么用由节点自己决定
     * （git 节点：克隆后校验 HEAD，不一致就取该 sha 并 checkout）。
     */
    public PipelineSpec render(String canvasJson, Map<String, PipelineConnectionRef> connections,
                               Map<String, String> pins) {
        // 解析画布后传入按连接 ID 查找的连接信息，以及按节点 ID 指定的提交版本。
        return renderer.render(PipelineCanvas.fromJson(canvasJson), WORKSPACE,
                connections == null ? Map.of() : connections,
                pins == null ? Map.of() : pins);
    }

    /**
     * 画布 JSON → YAML，给前端预览。**它同时是渲染器的主要自证**：
     * 平台渲染出来的东西用户能看见（spec §6）。
     */
    public String renderYaml(String canvasJson) {
        return Serialization.asYaml(render(canvasJson));
    }

    /**
     * 画布 JSON → YAML，**带上本次可用的连接**（预览 / 保存校验走这条）。
     *
     * <p>⚠️ 为什么预览与保存也要给连接：**带镜像节点的画布离开连接就渲染不出来** ——
     * 目标镜像地址 = 连接的 endpoint + 仓库路径 + tag，没有连接就没有地址，那个节点
     * 有意拒绝产出一个必然失败的镜像引用。所以「预览路径不给凭据」这条边界要收窄成
     * 「**不给凭据内容**」：连接以 endpoint 形式参与渲染（明文仍然只走运行那条路）。
     */
    public String renderYaml(String canvasJson, Map<String, PipelineConnectionRef> connections) {
        // 预览和保存校验共用渲染结果，渲染成功后才将流水线规格转换为 YAML。
        return Serialization.asYaml(render(canvasJson, connections));
    }

    /**
     * 连接列表 → 按 id 索引的 map（{@link PipelineRenderer} 要的形状）。
     * 同一个 id 出现多次只留一份；null / 空列表 → 空 map。
     */
    public static Map<String, PipelineConnectionRef> byId(List<PipelineConnectionRef> connections) {
        if (connections == null || connections.isEmpty()) {
            return Map.of();
        }
        Map<String, PipelineConnectionRef> out = new LinkedHashMap<>();
        for (PipelineConnectionRef c : connections) {
            if (c != null && c.id() != null) {
                out.put(c.id(), c);
            }
        }
        return out;
    }
}
