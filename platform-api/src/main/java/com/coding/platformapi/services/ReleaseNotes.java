package com.coding.platformapi.services;

import com.coding.data.models.system.PlatformPipelineRun;
import com.coding.platformapi.models.AppReleasePreviewView.CommitMessage;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 每次预览或创建独立收集，只引用本次镜像上游的提交。同一提交构建多个服务时只展示一次。 */
final class ReleaseNotes {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    static final int SUPPLEMENT_MAX = 512;
    private final Map<String, JsonNode> byRun = new HashMap<>();
    private final Map<String, CommitMessage> commits = new LinkedHashMap<>();

    /** 判断变更是否应计入发布说明。 */
    List<String> include(PlatformPipelineRun run, String imageNode) {
        if (run.getSourceJson() == null || run.getSourceJson().isBlank()) {
            return List.of();
        }
        JsonNode sources = byRun.computeIfAbsent(run.getRunName(), ignored -> {
            try {
                return JSON.readTree(run.getSourceJson());
            } catch (JacksonException e) {
                // 旧归档缺少源码信息时，仍然可以按摘要发布。
                return JSON.createArrayNode();
            }
        });
        if (sources == null || !sources.isArray()) {
            return List.of();
        }
        Set<String> upstream = PipelineCanvasMask.upstreamOf(run.getCanvasJson(), imageNode);
        Set<String> shas = new LinkedHashSet<>();
        for (JsonNode source : sources) {
            String sha = source.path("sha").asString("").trim();
            if (sha.isEmpty()) {
                continue;
            }
            boolean relevant = upstream.contains(source.path("nodeId").asString(""));
            // 老版本可能只归档 SHA。保留已有的追溯信息，但不把无法关联的提交正文写入发布说明。
            if (relevant || run.getCanvasJson() == null) {
                shas.add(sha);
            }
            // | !SourcePreviewService.isFullSha|提交说明只收录镜像节点上游的完整 SHA，同一提交的说明只保留一份。
            if (!relevant || !SourcePreviewService.isFullSha(sha) || commits.containsKey(sha)) {
                continue;
            }
            String message = source.path("message").asString("");
            if (message.isBlank()) {
                message = source.path("subject").asString("");
            }
            if (!message.isBlank()) {
                commits.put(sha, new CommitMessage(sha, message.replace("\r\n", "\n").strip()));
            }
        }
        return List.copyOf(shas);
    }

    List<CommitMessage> messages() {
        return List.copyOf(commits.values());
    }

    static String compose(List<CommitMessage> messages, String supplement, String automaticRun) {
        List<String> parts = new ArrayList<>();
        for (CommitMessage commit : messages) {
            String sha = commit.sha();
            parts.add("[" + sha.substring(0, Math.min(7, sha.length())) + "] " + commit.message());
        }
        if (automaticRun != null) {
            parts.add("流水线自动部署 " + automaticRun);
        }
        if (supplement != null && !supplement.isBlank()) {
            parts.add(parts.isEmpty() ? supplement.strip() : "补充说明\n" + supplement.strip());
        }
        return parts.isEmpty() ? null : String.join("\n\n", parts);
    }
}
