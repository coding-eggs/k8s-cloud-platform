package com.coding.k8score.pipeline;

import io.fabric8.tekton.v1.Step;
import io.fabric8.tekton.v1.TaskResult;

import java.util.List;

/**
 * 单个节点交给流水线渲染器的执行步骤、挂载要求和输出声明。
 *
 * @param steps 按执行顺序排列的容器步骤
 * @param workspaces 共享工作区之外的额外挂载，例如凭据文件和依赖缓存。预览会展示脚本，凭据只能通过文件提供
 * @param results 脚本写入的 Tekton 任务结果，按声明顺序写入 taskSpec。空列表表示省略该字段
 */
public record RenderedStep(List<Step> steps, List<WorkspaceRef> workspaces, List<TaskResult> results) {

    /**
     * 一个额外要挂的 workspace。
     *
     * @param name 额外挂载的工作区名称
     * @param mountPath 挂到容器里的哪个路径 —— **必须显式给**：Tekton 对没写 mountPath 的
     *                  workspace 默认挂到 {@code /workspace/<名字>}，而 {@code /workspace} 上
     *                  站着的是隐式共享 workspace 与 Tekton 自己的空目录（2026-10-15 踩过）。
     * @param subPath 凭据工作区只挂载所选连接的子目录，其他工作区留空
     */
    public record WorkspaceRef(String name, String mountPath, String subPath) {
        /** 共享卷和依赖缓存挂载整个工作区。 */
        public WorkspaceRef(String name, String mountPath) {
            this(name, mountPath, null);
        }
    }

    /** 仅使用共享工作区，且不发布任务结果。 */
    public RenderedStep(List<Step> steps) {
        this(steps, List.of(), List.of());
    }

    /** 需要额外挂载但不发布任务结果，例如启用依赖缓存的构建节点。 */
    public RenderedStep(List<Step> steps, List<WorkspaceRef> workspaces) {
        this(steps, workspaces, List.of());
    }
}
