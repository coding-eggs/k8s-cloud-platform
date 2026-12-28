package com.coding.k8score.pipeline;

import com.coding.common.models.pipeline.PipelineConnectionRef;
import com.coding.k8score.pipeline.RenderedStep.WorkspaceRef;

import java.nio.charset.StandardCharsets;
import java.util.Base64;

/** 任务按连接挂载运行 Secret 的独立子目录，目录名和键只由用途和连接 ID 决定。 */
public enum PipelineCredentialFile {
    GIT("git-", "git-credentials"),
    REGISTRY("registry-", "config.json");

    private final String prefix;
    private final String filename;

    PipelineCredentialFile(String prefix, String filename) {
        this.prefix = prefix;
        this.filename = filename;
    }

    /** 将 ID 编成单个安全路径段，避免用户输入改变挂载层级。 */
    public String key(PipelineConnectionRef connection) {
        byte[] id = connection.id().getBytes(StandardCharsets.UTF_8);
        return prefix + Base64.getUrlEncoder().withoutPadding().encodeToString(id);
    }

    /** 任务仍从固定位置读文件，只能看到自己选择的连接。 */
    public WorkspaceRef workspace(PipelineConnectionRef connection) {
        return new WorkspaceRef(PipelineRenderer.CREDS_WORKSPACE, PipelineRenderer.CREDS_MOUNT, key(connection));
    }

    /** 一个 Secret 键投影成所选目录下的一个文件。 */
    public String path(PipelineConnectionRef connection) {
        return key(connection) + "/" + filename;
    }
}
