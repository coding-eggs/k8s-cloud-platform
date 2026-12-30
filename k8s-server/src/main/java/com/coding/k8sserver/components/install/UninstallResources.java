package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/** 仅在一轮检查内复用 CRD 清单和受管资源。跨命名空间检查不使用租户选择器或安装时的缓存。 */
final class UninstallResources {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CRD = "CustomResourceDefinition";
    private static final String KEEP = "/metadata/annotations/helm.sh~1resource-policy";
    private static final Pattern GROUP = Pattern.compile("[a-z0-9]+(?:[.-][a-z0-9]+)*");
    private static final Pattern SEGMENT = Pattern.compile("[a-z0-9]+(?:-[a-z0-9]+)*");
    private final KubernetesClient client;
    private final ComponentReleaseGuard guard;
    private final List<JsonNode> manifest;
    private final Map<String, JsonNode> definitions = new TreeMap<>();
    private final Map<UninstallObject, JsonNode> owned = new HashMap<>();
    private final Map<UninstallObject, JsonNode> declared = new HashMap<>();
    private final Map<String, String> versions = new TreeMap<>();
    private final Map<String, String> observed = new TreeMap<>();
    private Consumer<Runnable> preparation;

    UninstallResources(KubernetesClient client, ComponentReleaseGuard guard, List<JsonNode> manifest) {
        this.client = client;
        this.guard = guard;
        this.manifest = manifest;
        refreshDefinitions();
    }

    /** 初次读取及等待终结器期间均在清单校验前执行。 */
    void refreshDefinitions() {
        definitions.clear();
        // 通过完整的 CRD 列表区分未安装的可选 API 与读取失败，禁止将 404 或权限不足视为无人使用。
        for (JsonNode definition : list("apiextensions.k8s.io/v1", CRD, "customresourcedefinitions")) {
            if (definitions.putIfAbsent(name(definition), definition) != null) {
                throw invalid(CRD);
            }
        }
    }

    /** 预检阶段仅登记清理动作，直到公共入口核对管理员、连接和全部资源版本后才可调用。 */
    void beforeHelm(List<UninstallObject> targets, Consumer<UninstallResources> recheck) {
        if (!targets.isEmpty()) {
            // 固定本轮核实过的顺序与目标，清理后再用新的集群快照检查业务使用者。
            List<UninstallObject> ordered = List.copyOf(targets);
            preparation = authorize -> OperatorRemoval.remove(this, ordered, authorize, recheck);
        }
    }

    Consumer<Runnable> preparation() {
        return preparation;
    }

    KubernetesClient client() {
        return client;
    }

    /** 控制器清理耗时较长，完成后重新读取保留对象和依赖。已删除的对象仍要在组件列表里确认消失。 */
    UninstallResources afterRemoval(Set<UninstallObject> removed) {
        List<JsonNode> remaining = manifest.stream()
                .filter(doc -> !removed.contains(UninstallObject.from(doc, guard.target().namespace()))).toList();
        return new UninstallResources(client, guard, remaining);
    }

    Map<String, JsonNode> definitions() {
        return definitions;
    }

    /** 仅参与确认。对可能受终结器影响的对象绑定身份和版本，不授予平台直接删除它们的权限。 */
    String observe(JsonNode item) {
        String uid = item.at("/metadata/uid").asString("");
        String version = item.at("/metadata/resourceVersion").asString("");
        if (uid.isBlank() || version.isBlank() || item.path("metadata").hasNonNull("deletionTimestamp")
                || observed.putIfAbsent(uid, version) != null) {
            throw invalid(item.path("kind").asString());
        }
        return uid;
    }

    Map<String, String> observed() {
        return observed;
    }

    Map<String, String> versions() {
        if (versions.isEmpty() || versions.size() != owned.size() || owned.size() < manifest.size()) {
            throw invalid("Helm");
        }
        return versions;
    }

    /** 逐项核对清单与线上对象，CRD 必须在两处都声明保留。仅在线上补注解无法保护旧清单。 */
    void verify(Set<String> retained, Predicate<UninstallObject> allowed) {
        Set<String> seen = new HashSet<>();
        for (JsonNode doc : manifest) {
            // 先按服务端类型和本组件允许的名称、作用域校验，再访问对应的集群对象。
            UninstallObject key = UninstallObject.from(doc, guard.target().namespace());
            boolean definition = CRD.equals(key.kind());
            if (definition ? !retained.contains(key.name()) : !allowed.test(key)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "发布含非预期的 " + key.kind() + "，不能卸载");
            }
            JsonNode live = definition ? definitions.get(key.name()) : read(key.path(), key.kind());
            // 版本来自线上对象，不使用清单中可能过期的 UID 和 resourceVersion。
            String version = ownedVersion(key, live);
            if (definition) {
                checkRetention(doc, live);
                seen.add(key.name());
            } else if (!doc.at(KEEP).isMissingNode() || !live.at(KEEP).isMissingNode()) {
                // 其余固定对象都应随发布清理，额外保留标记可能让卸载成功后还留下活动控制器。
                throw invalid(key.kind());
            }
            if (versions.putIfAbsent(key.path(), version) != null) {
                throw invalid(key.kind());
            }
            owned.put(key, live);
            declared.put(key, doc);
        }
        if (!seen.equals(retained)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "发布中的 CRD 清单不完整，请升级后再预检");
        }
    }

    private static void checkRetention(JsonNode doc, JsonNode live) {
        if (!"keep".equals(doc.at(KEEP).asString("")) || !"keep".equals(live.at(KEEP).asString(""))
                || live.at("/metadata/ownerReferences").size() > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "CRD " + name(doc) + " 缺少独立保留保护，请先通过平台升级组件，再重新预检");
        }
    }

    private String ownedVersion(UninstallObject key, JsonNode live) {
        if (live == null || !key.name().equals(name(live)) || !key.namespace().equals(namespace(live))
                || !key.kind().equals(live.path("kind").asString(""))
                || !key.version().equals(live.path("apiVersion").asString(""))) {
            throw invalid(key.kind());
        }
        JsonNode metadata = live.path("metadata");
        // 只取归属和版本字段。Secret 的内容及 managedFields 均不进入确认摘要。
        ObjectMeta meta = new ObjectMeta();
        meta.setName(key.name());
        meta.setUid(metadata.path("uid").asString(""));
        meta.setResourceVersion(metadata.path("resourceVersion").asString(""));
        meta.setLabels(Map.of("app.kubernetes.io/managed-by", metadata.at("/labels/app.kubernetes.io~1managed-by")
                .asString("")));
        meta.setAnnotations(Map.of("meta.helm.sh/release-name",
                metadata.at("/annotations/meta.helm.sh~1release-name").asString(""), "meta.helm.sh/release-namespace",
                metadata.at("/annotations/meta.helm.sh~1release-namespace").asString("")));
        if (!guard.owns(meta) || metadata.hasNonNull("deletionTimestamp")) {
            throw invalid(key.kind());
        }
        return guard.versionOf(meta);
    }

    /** 比较安装时下发的规则和现场配置，不能把手工增加的业务逻辑当作 Chart 默认配置。 */
    JsonNode declaredSpec(UninstallObject key) {
        JsonNode doc = declared.get(key);
        if (doc == null || !doc.path("spec").isObject()) {
            throw invalid(key.kind());
        }
        return doc.path("spec");
    }

    /** 各类型的集群列表还要反向覆盖 Helm 的同类对象，防止空列表或缺项误报。 */
    Set<UninstallObject> declaredObjects() {
        return Set.copyOf(declared.keySet());
    }

    /** 后置下发的规则不在 Helm 内。组件先逐项比对配置，这里再绑定平台归属、位置与版本。 */
    void auxiliary(UninstallObject key, JsonNode resource, String code) {
        JsonNode metadata = resource.path("metadata");
        JsonNode labels = metadata.path("labels");
        String uid = metadata.path("uid").asString("");
        String version = metadata.path("resourceVersion").asString("");
        if (!key.equals(UninstallObject.from(resource, "")) || uid.isBlank() || version.isBlank()
                || !"true".equals(labels.path("platform.coding/managed").asString(""))
                || !code.equals(labels.path("platform.coding/component").asString(""))
                || metadata.hasNonNull("deletionTimestamp") || metadata.path("ownerReferences").size() > 0
                || metadata.path("annotations").has("meta.helm.sh/release-name")
                || owned.putIfAbsent(key, resource) != null || versions.putIfAbsent(key.path(), uid + ":" + version) != null) {
            throw invalid(key.kind());
        }
    }

    /** 必备对象须确实在当前 Helm 清单或已核实的后置规则中，不能只凭相同前缀豁免。 */
    JsonNode require(String kind, String namespace, String name) {
        JsonNode resource = owned.get(new UninstallObject(kind, namespace, name));
        if (resource == null) {
            throw invalid(kind);
        }
        return resource;
    }

    /** 只豁免刚核对过的同一对象。两次读取之间被替换或更新时，须重新检查。 */
    boolean contains(String kind, JsonNode object) {
        JsonNode known = owned.get(new UninstallObject(kind, namespace(object), name(object)));
        return known != null && known.at("/metadata/uid").equals(object.at("/metadata/uid"))
                && known.at("/metadata/resourceVersion").equals(object.at("/metadata/resourceVersion"));
    }

    /** 根据 CRD 上唯一、对外服务的存储版本列举所有实例，兼容同一类型同时提供多个版本。 */
    JsonNode instances(String crdName) {
        JsonNode definition = definitions.get(crdName);
        if (definition == null || definition.path("metadata").hasNonNull("deletionTimestamp")) {
            throw invalid(crdName);
        }
        JsonNode spec = definition.path("spec");
        String group = spec.path("group").asString("");
        String plural = spec.at("/names/plural").asString("");
        String kind = spec.at("/names/kind").asString("");
        String listKind = spec.at("/names/listKind").asString(kind + "List");
        if (!GROUP.matcher(group).matches() || !SEGMENT.matcher(plural).matches() || kind.isBlank()
                || !crdName.equals(plural + "." + group) || !spec.path("versions").isArray()) {
            throw invalid(crdName);
        }
        String storage = null;
        for (JsonNode version : spec.path("versions")) {
            if (!version.path("storage").asBoolean(false)) {
                continue;
            }
            if (storage != null || !version.path("served").asBoolean(false)) {
                throw invalid(crdName);
            }
            storage = version.path("name").asString("");
        }
        if (storage == null || !SEGMENT.matcher(storage).matches()) {
            throw invalid(crdName);
        }
        return items(group + "/" + storage, kind, plural, listKind);
    }

    JsonNode list(String version, String kind, String plural) {
        return items(version, kind, plural, kind + "List");
    }

    /** 直接读取原始列表，避免缺少 items 被客户端映射为空集合。列表项可能省略 kind 和 apiVersion。 */
    private JsonNode items(String version, String kind, String plural, String listKind) {
        JsonNode page = read(path(version, plural), kind);
        if (!version.equals(page.path("apiVersion").asString("")) || !listKind.equals(page.path("kind").asString(""))
                || !page.path("items").isArray() || !complete(page.path("metadata"))) {
            throw invalid(kind);
        }
        for (JsonNode item : page.path("items")) {
            if (!(item instanceof ObjectNode row) || !validMetadata(item)
                    || item.has("kind") && !kind.equals(item.path("kind").asString(""))
                    || item.has("apiVersion") && !version.equals(item.path("apiVersion").asString(""))) {
                throw invalid(kind);
            }
            // 强类型列表允许省略单项类型。只在确认集合与显式类型一致后恢复，供归属链和单对象校验。
            row.put("kind", kind);
            row.put("apiVersion", version);
        }
        return page.path("items");
    }

    private static boolean validMetadata(JsonNode item) {
        JsonNode metadata = item.path("metadata");
        JsonNode owners = metadata.path("ownerReferences");
        JsonNode annotations = metadata.path("annotations");
        return metadata.path("name").isString() && !name(item).isBlank()
                && (owners.isMissingNode() || owners.isArray())
                && (annotations.isMissingNode() || annotations.isObject());
    }

    private static boolean complete(JsonNode metadata) {
        if (metadata.isMissingNode()) {
            return true;
        }
        JsonNode token = metadata.path("continue");
        JsonNode count = metadata.path("remainingItemCount");
        return metadata.isObject() && !metadata.hasNonNull("shardInfo")
                && (token.isMissingNode() || token.isString() && token.asString().isEmpty())
                && (count.isMissingNode() || count.isIntegralNumber() && count.asLong(-1) == 0);
    }

    static String path(String version, String plural) {
        return ("v1".equals(version) ? "/api/" : "/apis/") + version + "/" + plural;
    }

    private JsonNode read(String path, String kind) {
        try {
            return JSON.readTree(client.raw(path));
        } catch (KubernetesClientException | JacksonException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "无法完整读取 " + kind + "，请核对权限和连接", failure);
        }
    }

    static String name(JsonNode resource) {
        return resource.at("/metadata/name").asString("");
    }

    static String namespace(JsonNode resource) {
        return resource.at("/metadata/namespace").asString("");
    }

    /** 仅返回定位占用所需的资源身份，不展示注解、清单、地址或凭据。 */
    static CloudPlatformException busy(String kind, JsonNode resource) {
        String ns = namespace(resource);
        String location = ns.isEmpty() ? name(resource) : ns + "/" + name(resource);
        return new CloudPlatformException(EnumResponseType.ERROR, kind + " " + location + " 仍在使用该组件，请先迁移或清理");
    }

    static CloudPlatformException invalid(String kind) {
        return new CloudPlatformException(EnumResponseType.ERROR, "无法核实 " + kind + " 的归属、版本或完整性，不能卸载");
    }
}
