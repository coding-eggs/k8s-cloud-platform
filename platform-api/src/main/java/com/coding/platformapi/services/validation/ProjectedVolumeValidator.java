package com.coding.platformapi.services.validation;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.VolumeDTO;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.NavigableSet;
import java.util.Set;
import java.util.TreeSet;

/** 工作负载和应用发布共用的投影卷校验。只核对声明的文件，不读取集群资源或凭据。 */
public final class ProjectedVolumeValidator {

    private static final int MAX_MODE = 511;
    private static final Set<String> KEY_TYPES = Set.of(
            "RSA3072", "RSA4096", "ECDSAP256", "ECDSAP384", "ECDSAP521", "ED25519");
    private static final List<String> CERTIFICATE_PATHS = List.of("credentialBundlePath", "keyPath", "certificateChainPath");

    private ProjectedVolumeValidator() {
    }

    /**
     * 检查工作负载中的投影配置，同时核对声明类型和实际子对象。
     *
     * @param volume 工作负载的一条卷定义，非投影卷沿用各自的校验
     * @throws CloudPlatformException 卷为空或投影内容不合法
     */
    public static void validate(VolumeDTO volume) {
        if (volume == null) {
            throw invalid("卷定义不能为空");
        }
        if (volume.getProjected() != null || "projected".equals(volume.getType())) {
            // DTO 与应用快照使用同一份字段结构。只转投影子树，不改写原始表单。
            validateProjection(volume.getName(), JsonMapper.shared().valueToTree(volume.getProjected()));
        }
    }

    /**
     * 在应用草稿规整或发布清理前检查原始投影。
     *
     * @param name 卷名，用于定位错误
     * @param projected 尚未转换权限或清理空字段的 projected 子对象
     * @throws CloudPlatformException 来源、证书配置、文件权限或输出路径不合法
     */
    public static void validate(String name, Map<?, ?> projected) {
        // 与工作负载按同一套 JSON 字段校验，避免将应用快照反序列化为 DTO 后再覆盖原始内容。
        validateProjection(name, JsonMapper.shared().valueToTree(projected));
    }

    private static void validateProjection(String name, JsonNode projected) {
        JsonNode sources = projected.path("sources");
        if (!sources.isArray() || sources.isEmpty()) {
            throw invalid("卷 " + name + " 的 projected 至少需要一个投影来源");
        }
        String field = "volumes[" + name + "].projected";
        // 在应用配置调用 intValue() 前检查原始值，避免越界整数截断后成为合法权限。
        checkMode(projected.get("defaultMode"), field + ".defaultMode");
        NavigableSet<String> paths = new TreeSet<>();
        int ordinal = 0;
        for (JsonNode source : sources) {
            // 序号只标记错误位置，同一卷的所有来源共用一个文件目录。
            checkSource(source, field + ".sources[" + ordinal++ + "]", paths);
        }
        // 文件不能同时作为其他文件的父目录。按带斜杠的前缀查找，避免把 tls 和 tls-backup 误判为冲突。
        for (String file : paths) {
            String directory = file + "/";
            String candidate = paths.ceiling(directory);
            if (candidate != null && candidate.startsWith(directory)) {
                throw invalid(field + ".sources 中的文件路径不能同时作为其他文件的目录");
            }
        }
    }

    /** 表单会保留未选分支的 null，只有非空子对象参与六选一判断。 */
    private static void checkSource(JsonNode source, String field, Set<String> paths) {
        if (!source.isObject()) {
            throw invalid(field + " 必须是投影来源对象");
        }
        List<String> kinds = source.propertyNames().stream().filter(source::hasNonNull).toList();
        if (kinds.size() != 1 || !source.get(kinds.getFirst()).isObject()) {
            throw invalid(field + " 必须且只能配置一种投影来源");
        }
        String kind = kinds.getFirst();
        JsonNode config = source.get(kind);
        String prefix = field + "." + kind;
        switch (kind) {
            // 未设置 items 时投影所有键，不能从资源名推测文件名。
            case "configMap", "secret" -> {
                requireText(config, "name", prefix);
                checkItems(config.get("items"), prefix, paths, false);
            }
            case "downwardAPI" -> checkItems(config.get("items"), prefix, paths, true);
            // 此处只检查声明的文件，令牌禁用和 Secret 用途校验仍由执行面负责。
            case "serviceAccountToken" -> checkPath(config.get("path"), prefix + ".path", paths);
            case "clusterTrustBundle" -> checkTrustBundle(config, prefix, paths);
            case "podCertificate" -> checkCertificate(config, prefix, paths);
            default -> throw invalid(field + " 不支持该投影来源");
        }
    }

    private static void checkItems(JsonNode items, String field, Set<String> paths, boolean downward) {
        if (items == null || items.isNull()) {
            return;
        }
        if (!items.isArray()) {
            throw invalid(field + ".items 必须是文件列表");
        }
        int ordinal = 0;
        for (JsonNode item : items) {
            String file = field + ".items[" + ordinal++ + "]";
            if (!item.isObject()) {
                throw invalid(file + " 必须是文件对象");
            }
            // Downward API 取 Pod 或容器字段，ConfigMap 和 Secret 则通过键名取值。
            if (downward) {
                checkReference(item, file);
            } else {
                requireText(item, "key", file);
            }
            // 文件覆盖权限与卷默认权限分别校验，零值是显式权限。
            checkMode(item.get("mode"), file + ".mode");
            // 每个文件都与前面来源已经声明的相对路径比较。
            checkPath(item.get("path"), file + ".path", paths);
        }
    }

    private static void checkReference(JsonNode item, String field) {
        if (item.hasNonNull("fieldRef") == item.hasNonNull("resourceFieldRef")) {
            throw invalid(field + " 必须且只能设置 fieldRef 或 resourceFieldRef");
        }
        if (item.hasNonNull("fieldRef")) {
            requireText(item.get("fieldRef"), "fieldPath", field + ".fieldRef");
        } else {
            requireText(item.get("resourceFieldRef"), "resource", field + ".resourceFieldRef");
        }
    }

    private static void checkTrustBundle(JsonNode trust, String field, Set<String> paths) {
        boolean byName = hasText(trust.get("name"));
        if (byName == hasText(trust.get("signerName"))) {
            throw invalid(field + " 必须且只能设置 name 或 signerName");
        }
        // 显式 {} 也属于选择器，只允许绑定到 signerName。
        if (byName && trust.hasNonNull("labelSelector")) {
            throw invalid(field + ".labelSelector 只能与 signerName 一起使用");
        }
        if (trust.hasNonNull("labelSelector")) {
            // 在清理空字段前检查原始条件，避免错误行被折叠为匹配全部的空选择器。
            checkSelector(trust.get("labelSelector"), field + ".labelSelector");
        }
        checkPath(trust.get("path"), field + ".path", paths);
    }

    /** 空条件集合合法，条件里的空行不能在清理时被悄悄删除。 */
    private static void checkSelector(JsonNode selector, String field) {
        if (!selector.isObject() || !Set.of("matchLabels", "matchExpressions").containsAll(selector.propertyNames())) {
            throw invalid(field + " 只支持 matchLabels 和 matchExpressions");
        }
        if (selector.hasNonNull("matchLabels")) {
            JsonNode labels = selector.get("matchLabels");
            // 标签值允许空字符串，null 则不能作为标签值提交。
            if (!labels.isObject() || labels.properties().stream()
                    .anyMatch(entry -> entry.getKey().isBlank() || !entry.getValue().isString())) {
                throw invalid(field + ".matchLabels 需要有效的标签名和字符串值");
            }
        }
        if (!selector.hasNonNull("matchExpressions")) {
            return;
        }
        JsonNode expressions = selector.get("matchExpressions");
        if (!expressions.isArray()) {
            throw invalid(field + ".matchExpressions 必须是表达式列表");
        }
        for (JsonNode expression : expressions) {
            // 集合运算需要值列表，存在性判断不能带值，空行也不能被折叠成匹配全部。
            checkExpression(expression, field + ".matchExpressions");
        }
    }

    private static void checkExpression(JsonNode expression, String field) {
        requireText(expression, "key", field);
        JsonNode values = expression.path("values");
        if (expression.hasNonNull("values") && (!values.isArray() || values.valueStream().anyMatch(v -> !v.isString()))) {
            throw invalid(field + ".values 必须是字符串列表");
        }
        boolean hasValues = values.isArray() && !values.isEmpty();
        switch (expression.path("operator").asString("")) {
            case "In", "NotIn" -> {
                if (!hasValues) {
                    throw invalid(field + " 使用 In 或 NotIn 时必须填写 values");
                }
            }
            case "Exists", "DoesNotExist" -> {
                if (hasValues) {
                    throw invalid(field + " 使用 Exists 或 DoesNotExist 时不能设置 values");
                }
            }
            default -> throw invalid(field + ".operator 仅支持 In、NotIn、Exists 和 DoesNotExist");
        }
    }

    private static void checkCertificate(JsonNode certificate, String field, Set<String> paths) {
        requireText(certificate, "signerName", field);
        if (!KEY_TYPES.contains(certificate.path("keyType").asString(""))) {
            throw invalid(field + ".keyType 请选择支持的密钥类型");
        }
        boolean specified = false;
        for (String key : CERTIFICATE_PATHS) {
            JsonNode path = certificate.get(key);
            if (path == null || path.isNull() || path.isString() && path.asString().isEmpty()) {
                continue;
            }
            // 可同时输出证书包和单独的私钥、证书链，每条路径独立占用一个文件名。
            checkPath(path, field + "." + key, paths);
            specified = true;
        }
        if (!specified) {
            throw invalid(field + " 至少填写一条路径（credentialBundlePath、keyPath、certificateChainPath）");
        }
    }

    private static void checkMode(JsonNode mode, String field) {
        if (mode == null || mode.isNull()) {
            return;
        }
        if (!mode.isIntegralNumber() || !mode.canConvertToInt() || mode.intValue() < 0 || mode.intValue() > MAX_MODE) {
            throw invalid(field + " 必须是 0 到 511 的十进制整数，例如 420 对应八进制 0644");
        }
    }

    /** 按 Kubernetes 卷内路径检查，不使用平台 API 所在操作系统的路径规则。 */
    private static void checkPath(JsonNode value, String field, Set<String> paths) {
        if (!hasText(value)) {
            throw invalid(field + " 不能为空");
        }
        String path = value.asString();
        // 文件落盘时会清理重复的分隔符和单点段，只用清理后的路径判重，不改写原始配置。
        List<String> parts = Arrays.stream(path.split("/")).filter(part -> !part.isEmpty() && !".".equals(part)).toList();
        if (path.startsWith("/") || parts.isEmpty() || parts.getFirst().startsWith("..") || parts.contains("..")) {
            throw invalid(field + " 必须是卷内相对路径，不能以 .. 开头或包含 .. 路径段");
        }
        if (!paths.add(String.join("/", parts))) {
            throw invalid(field + " 与同一投影卷中的文件路径重复");
        }
    }

    private static void requireText(JsonNode object, String key, String field) {
        if (!hasText(object.get(key))) {
            throw invalid(field + "." + key + " 不能为空");
        }
    }

    private static boolean hasText(JsonNode value) {
        return value != null && value.isString() && !value.asString().isBlank();
    }

    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
