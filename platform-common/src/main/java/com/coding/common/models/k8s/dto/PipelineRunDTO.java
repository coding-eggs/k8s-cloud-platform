package com.coding.common.models.k8s.dto;

import com.coding.common.models.k8s.BaseResources;
import com.coding.common.models.pipeline.PipelineConnectionRef;
import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Map;
import lombok.Data;
import lombok.EqualsAndHashCode;

/**
 * 一次流水线运行（集群里的 {@code PipelineRun}，**命名空间级、租户域**）。
 * 端点走 k8s-server {@code /pipelineruns}（分配表三元组边界）。
 *
 * <p>⚠️ 本 DTO 只建模读出、创建与取消需要的东西。
 *
 * <p>⚠️ <b>创建时带的是「画布」，不是渲染结果</b>（spec §7 的改定块）：
 * platform-api 不依赖 k8s-core/fabric8，所以「画布 → PipelineSpec」由 **k8s-server** 做
 * （{@code PipelineRunOperations.create} 里调渲染器），内联进 {@code spec.pipelineSpec}。
 * 集群里仍然不留 {@code Pipeline} 对象。
 */
@Schema(description = "集群中的流水线运行信息")
@Data
@EqualsAndHashCode(callSuper = true)
public class PipelineRunDTO extends BaseResources {

    /** create 时用：平台自己的**画布 JSON**。由 k8s-server 渲染成内联的 PipelineSpec */
    @Schema(description = "画布 JSON。create 时必填")
    private String pipelineCanvasJson;

    /**
     * 本次运行可用的连接（**已授权、已解密**）。只有 create 那条路径会带。
     *
     * <p>⚠️ 它们是给 k8s-server 建 Secret 用的（凭据以文件形式挂进 Pod），
     * **绝不进渲染结果** —— 预览页会把渲染结果原样给用户看。
     */
    @Schema(description = "画布里引用到的连接（含凭据）。仅 create 时传")
    private List<PipelineConnectionRef> connections;

    /**
     * 本次运行**钉住**的 git 提交：画布节点 id → 完整 commit sha。只有 create 那条路径会带。
     *
     * <p>「先看后跑」的执行契约：用户触发前看到的那个提交，就是这次真正构建的那个。渲染层把它
     * 交给 git 节点 —— 克隆后校验 HEAD，不一致就取该 sha 并 checkout；取不到就**失败**，
     * 绝不悄悄换成别的提交（那样预览与产物就对不上了）。
     *
     * <p>⚠️ 只对<b>本次真要跑的</b> git 节点生效：被屏蔽的节点不在裁剪后的画布里，渲染器根本看不到它。
     */
    @Schema(description = "钉住的 git 提交（画布节点 id → 完整 sha）。仅 create 时传")
    private Map<String, String> sourcePins;

    /**
     * 本次运行绑定的工作区 PVC 名。**创建时必填**：
     * 首跑由 platform-api 生成 {@code platform-pipeline-ws-<runName>}；重试沿用父运行那一块。
     *
     * <p>⚠️ 名字由 platform-api 定，k8s-server 只负责「新建就建、沿用就校验并刷新 TTL」——
     * 名字只有一个落点，两个模块不需要各自拼前缀。
     */
    @Schema(description = "工作区 PVC 名。create 时必填")
    private String workspacePvc;

    /**
     * 这块工作区是**沿用**的（重试）还是本次新建的（首跑）。
     *
     * <p>⚠️ 必须区分：沿用而卷不存在时**不能重建一块空的** —— 那会让重试在一个空工作区上跑，
     * 看起来成功、产物却全缺。此时要如实报「工作区已过期」。
     */
    @Schema(description = "true = 沿用具名工作区（重试）；false = 本次新建")
    private boolean reuseWorkspace;

    /**
     * 这个集群的 Tekton 允不允许一个 TaskRun 挂两块 PVC 类 workspace
     * （{@code coschedule=pipelineruns}；见 {@code docs/development/cluster-prerequisites.md}）。
     *
     * <p>⚠️ <b>由 k8s-server 的创建入口填</b>（{@code PipelineRunController.beforeCreate} 里探）：
     * 读那个配置要 admin 凭据（配置在 {@code tekton-pipelines} 命名空间，租户 SA 读不到），
     * 而租户自管轨创建用的是租户 SA。
     *
     * <p>⚠️ 默认 false = **fail-closed**：拿不到这个事实就不给缓存挂 PVC（退化成这次运行自己的
     * 空目录，照样能跑），因为在真的不支持多 workspace 的集群上挂两块会让**运行直接判失败**。
     */
    @Schema(description = "是否允许给构建缓存挂 PVC（k8s-server 创建入口填；false = 退化空目录）")
    private boolean cacheWorkspaceAllowed;

    /** 平台的流水线 id —— 用于运行历史列表按流水线过滤 */
    @Schema(description = "平台侧流水线 id")
    private String pipelineId;

    /** RUNNING / SUCCEEDED / FAILED / CANCELLED / TIMEOUT（只读，converter 填） */
    @Schema(description = "RUNNING / SUCCEEDED / FAILED / CANCELLED / TIMEOUT（只读，converter 填）")
    private String status;

    @Schema(description = "原因说明")
    private String reason;

    @Schema(description = "开始时间")
    private String startTime;

    @Schema(description = "流水线运行完成时间")
    private String completionTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/pipelineruns";
    }
}
