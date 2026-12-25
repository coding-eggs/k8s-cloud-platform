package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.pipeline.MavenBuildParameters;
import com.fasterxml.jackson.annotation.JsonInclude;
import org.eclipse.jgit.lib.Repository;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static com.coding.platformapi.services.PipelineCanvasMask.invalid;
import static com.coding.platformapi.services.PipelineCanvasMask.text;

/**
 * 单次运行的覆盖项。客户端只能按节点指定这些值，不能提交替代画布、脚本或连接。
 *
 * @param revisionOverrides 各节点的源码版本覆盖值
 * @param mavenProfiles Maven 构建配置选择
 * @param skipTests 跳过测试的设置
 * @param imageTags 镜像标签覆盖值
 * @param imageTagSources 镜像标签来源
 * @param autoDeploy 自动部署配置
 */
@Schema(description = "单次流水线运行的节点参数覆盖与自动部署配置")
@JsonInclude(JsonInclude.Include.NON_EMPTY)
public record PipelineRunParameters(
        @Schema(description = "各节点的源码版本覆盖值") Map<String, String> revisionOverrides,
        @Schema(description = "Maven 构建配置选择") Map<String, String> mavenProfiles,
        @Schema(description = "跳过测试的设置") Map<String, Boolean> skipTests,
        @Schema(description = "镜像标签覆盖值") Map<String, String> imageTags,
        @Schema(description = "镜像标签来源") Map<String, String> imageTagSources,
        @Schema(description = "自动部署配置") PipelineAutoDeployService.Target autoDeploy) {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final Pattern TAG = Pattern.compile("[a-zA-Z0-9_][a-zA-Z0-9_.-]{0,127}");
    private static final Set<String> DYNAMIC_TAG_SOURCES = Set.of("time", "git-sha", "run-id");

    /** 预览与运行从相同的已保存定义开始，各自只修改内存中的副本。 */
    String apply(String canvas, Set<String> masked, boolean preview) {
        JsonNode root = PipelineCanvasMask.root(canvas);
        Map<String, ObjectNode> nodes = new HashMap<>();
        for (JsonNode n : root.path("nodes")) {
            if (n instanceof ObjectNode node && !masked.contains(text(node, "id"))) {
                nodes.put(text(node, "id"), node);
            }
        }
        if (revisionOverrides != null) {
            revisionOverrides.forEach((id, revision) -> {
                ObjectNode config = config(nodes, id, "git");
                // 空串明确选择远端 HEAD。Tekton 会在 shell 引号内也展开 $(...)。
                if (revision == null || revision.length() > 1024 || revision.contains("$(")
                        || (!revision.isEmpty() && !Repository.isValidRefName("refs/heads/" + revision))) {
                    throw invalid("无效的 Git 分支或标签：" + id);
                }
                config.put("revision", revision);
            });
        }
        // 预览分支在应用源码版本覆盖后返回，后面的 Maven、镜像标签和自动部署参数不参与这一步。
        if (preview) {
            return JSON.writeValueAsString(root);
        }
        if (mavenProfiles != null) {
            mavenProfiles.forEach((id, profile) -> {
                ObjectNode config = config(nodes, id, "java");
                if (!MavenBuildParameters.allowsProfile(text(config, "command"))) {
                    throw invalid("自定义命令没有引用 ${MAVEN_PROFILE}：" + id);
                }
                MavenBuildParameters.validateProfile(profile);
                config.put("mavenProfile", profile);
            });
        }
        if (skipTests != null) {
            skipTests.forEach((id, skip) -> {
                ObjectNode config = config(nodes, id, "java");
                if (skip == null || !MavenBuildParameters.allowsSkipTests(text(config, "command"))) {
                    throw invalid("跳过测试需要布尔值，且自定义命令必须引用 ${SKIP_TESTS}：" + id);
                }
                config.put("skipTests", skip.toString());
            });
        }
        // 动态 Tag 由镜像节点按本次渲染时间、实际提交或运行名生成，不在 API 侧提前求值。
        if (imageTagSources != null) {
            imageTagSources.forEach((id, source) -> {
                ObjectNode config = config(nodes, id, "image");
                if (source == null || !DYNAMIC_TAG_SOURCES.contains(source)) {
                    throw invalid("无效的镜像 Tag 来源：" + id);
                }
                if (imageTags != null && imageTags.containsKey(id)) {
                    throw invalid("镜像节点不能同时指定固定 Tag 和动态来源：" + id);
                }
                config.put("tagSource", source);
                config.remove("fixedTag");
            });
        }
        if (imageTags != null) {
            imageTags.forEach((id, tag) -> {
                ObjectNode config = config(nodes, id, "image");
                if (tag == null || !TAG.matcher(tag).matches()) {
                    throw invalid("无效的镜像 Tag：" + id);
                }
                config.put("tagSource", "fixed");
                config.put("fixedTag", tag);
            });
        }
        if (autoDeploy != null) {
            for (PipelineAutoDeployService.Binding binding : autoDeploy.bindings()) {
                config(nodes, binding.nodeId(), "image");
            }
        }
        for (ObjectNode node : nodes.values()) {
            JsonNode cfg = node.path("config");
            if ("java".equals(text(node, "type")) && text(cfg, "command").contains("${MAVEN_PROFILE}")
                    && text(cfg, "mavenProfile").isBlank()) {
                throw invalid("请提供 Maven Profile：" + text(node, "id"));
            }
        }
        return JSON.writeValueAsString(root);
    }

    private static ObjectNode config(Map<String, ObjectNode> nodes, String id, String type) {
        ObjectNode node = nodes.get(id);
        if (node == null || !type.equals(text(node, "type"))) {
            throw invalid("运行参数引用的节点不存在、已屏蔽或类型不匹配：" + id);
        }
        if (node.path("config").isNull() || !node.has("config")) {
            return node.putObject("config");
        }
        if (node.path("config") instanceof ObjectNode config) {
            return config;
        }
        throw invalid("节点配置格式错误：" + id);
    }

    /** 构建重试继承父运行配置，发布授权只对原运行有效。 */
    static String forRetry(String parametersJson) {
        if (parametersJson == null || parametersJson.isBlank()) {
            return null;
        }
        ObjectNode parameters = (ObjectNode) JSON.readTree(parametersJson);
        parameters.remove("autoDeploy");
        return parameters.isEmpty() ? null : JSON.writeValueAsString(parameters);
    }
}
