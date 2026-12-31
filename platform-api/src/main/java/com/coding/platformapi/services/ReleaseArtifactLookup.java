package com.coding.platformapi.services;

import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformPipelineRun;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 从同一应用位置的成功归档中识别已锁定摘要的镜像，只为发布说明提供来源。 */
@Component
@RequiredArgsConstructor
class ReleaseArtifactLookup {

    /**
     * 制品对应的流水线运行和节点。
     *
     * @param run 匹配产物的流水线运行
     * @param nodeName 产出镜像的节点名
     */
    record Match(PlatformPipelineRun run, String nodeName) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final PlatformPipelineRunMapper runs;

    /** 查询与发布关联的制品信息。 */
    Map<String, Match> find(PlatformApplication app, Map<String, String> images) {
        if (images == null || images.isEmpty()) {
            return Map.of();
        }
        Map<String, String> pinned = new HashMap<>();
        for (String image : images.values()) {
            int at = image == null ? -1 : image.lastIndexOf('@');
            if (at < 0) {
                continue;
            }
            PipelineImageArtifact parsed =
                    PipelineImageArtifact.from("", image.substring(0, at), image.substring(at + 1));
            if (parsed != null && image.equals(parsed.image() + "@" + parsed.digest())) {
                pinned.put(image, parsed.digest());
            }
        }
        if (pinned.isEmpty()) {
            return Map.of();
        }

        List<String> digests = pinned.values().stream().distinct().toList();
        Map<String, Candidate> candidates = new HashMap<>();
        for (PlatformPipelineRun run : runs.listArtifactSources(app.getTenantId(), app.getClusterId(), app.getNamespace(), digests)) {
            // MySQL 的默认排序规则可能忽略大小写；归属与完整镜像在此精确比对。
            if (!"SUCCEEDED".equals(run.getStatus()) || !Objects.equals(app.getTenantId(), run.getTenantId())
                    || !Objects.equals(app.getClusterId(), run.getClusterId())
                    || !Objects.equals(app.getNamespace(), run.getNamespace())) {
                continue;
            }
            JsonNode sources = entries(run.getSourceJson());
            for (JsonNode artifact : entries(run.getArtifactsJson())) {
                String image = artifact.path("image").asString("") + "@" + artifact.path("digest").asString("");
                if (!pinned.containsKey(image)) {
                    continue;
                }
                String node = artifact.path("nodeName").asString("");
                candidates.merge(image, candidate(run, node, sources), Candidate::merge);
            }
        }
        Map<String, Match> result = new LinkedHashMap<>();
        images.forEach((key, image) -> {
            Candidate found = candidates.get(image);
            if (found != null && found.match() != null) {
                result.put(key, found.match());
            }
        });
        return result;
    }

    /**
     * 源码仓库及提交标识。
     *
     * @param repository 源码仓库
     * @param sha 提交哈希
     */
    private record Commit(String repository, String sha) {}

    /**
     * 相同提交重复构建可复用信息最完整的一份；不同提交或来源无法核实则不推断。
     *
     * @param match 匹配的构建记录
     * @param commits 构建关联的源码提交
     * @param described 有提交正文或标题的源码项数
     * @param messages 有提交正文的源码项数
     */
    private record Candidate(Match match, Set<Commit> commits, int described, int messages) {
        static final Candidate UNKNOWN = new Candidate(null, Set.of(), 0, 0);

        Candidate merge(Candidate other) {
            if (!commits.equals(other.commits)) {
                return UNKNOWN;
            }
            // 提交集合一致时，先比较有标题或正文的来源记录数，再比较有正文的记录数。
            if (described != other.described) {
                return described > other.described ? this : other;
            }
            return messages >= other.messages ? this : other;
        }
    }

    private static Candidate candidate(PlatformPipelineRun run, String node, JsonNode sources) {
        if (node.isBlank()) {
            return Candidate.UNKNOWN;
        }
        Set<String> upstream = PipelineCanvasMask.upstreamOf(run.getCanvasJson(), node);
        Set<Commit> commits = new HashSet<>();
        int described = 0;
        int messages = 0;
        for (JsonNode source : sources) {
            if (!upstream.contains(source.path("nodeId").asString(""))) {
                continue;
            }
            String sha = source.path("sha").asString("").trim();
            if (!SourcePreviewService.isFullSha(sha)) {
                return Candidate.UNKNOWN;
            }
            commits.add(new Commit(source.path("repo").asString("").trim(), sha));
            boolean message = !source.path("message").asString("").isBlank();
            if (message) {
                messages++;
            }
            if (message || !source.path("subject").asString("").isBlank()) {
                described++;
            }
        }
        return commits.isEmpty() ? Candidate.UNKNOWN : new Candidate(new Match(run, node), commits, described, messages);
    }

    private static JsonNode entries(String json) {
        if (json == null || json.isBlank()) {
            return JSON.createArrayNode();
        }
        try {
            JsonNode value = JSON.readTree(json);
            if (value.isArray()) {
                return value;
            }
        } catch (RuntimeException ignored) {
            // 老归档损坏时不能用它推断来源，也不能阻断用户正常发布。
        }
        return JSON.createArrayNode();
    }
}
