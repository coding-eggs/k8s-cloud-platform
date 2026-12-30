package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.GZIPInputStream;

/**
 * Helm 卸载依据最近修订保存的清单。仅在内存中解析，不记录 Secret、values 或模板正文。
 *
 * @param history 按修订号排序的发布身份版本
 * @param objects 当前发布清单里的资源，仅用于与当前组件的固定范围及线上归属比对
 */
record HelmUninstallManifest(Map<Long, String> history, List<JsonNode> objects) {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final int MAX_RELEASE_BYTES = 16 * 1024 * 1024;

    /** 所有修订必须同属平台。当前修订由最大修订号决定，不采用列表顺序或回退到旧的成功版本。 */
    static HelmUninstallManifest read(KubernetesClient client, String cluster, ComponentReleaseGuard guard) {
        TreeMap<Long, String> versions = new TreeMap<>();
        Secret current = null;
        for (Secret secret : guard.history(client)) {
            // 同名发布混入外部修订或存在未完成操作时，不能只根据最新一条记录接管。
            long number = guard.revision(secret, cluster, true);
            if (versions.putIfAbsent(number, guard.versionOf(secret.getMetadata())) != null) {
                throw invalid();
            }
            if (number == versions.lastKey()) {
                current = secret;
            }
        }
        if (current == null || current.getData() == null || current.getData().get("release") == null) {
            throw invalid();
        }
        String status = current.getMetadata().getLabels().get("status");
        // 先解开两层编码并限制解压大小，再将存储内容和 Secret 元数据逐项核对。
        JsonNode payload = decode(current.getData().get("release"));
        ComponentUninstallTarget target = guard.target();
        if (!("deployed".equals(status) || "failed".equals(status))
                || !status.equals(payload.at("/info/status").asString(""))
                || !payload.path("version").isIntegralNumber() || versions.lastKey() != payload.path("version").asLong()
                || !target.namespace().equals(payload.path("namespace").asString(""))
                || !target.releaseName().equals(payload.path("name").asString(""))
                || !guard.displayName().equals(payload.at("/chart/metadata/name").asString(""))
                || !target.chartVersion().equals(payload.at("/chart/metadata/version").asString(""))) {
            throw invalid();
        }
        // 当前五个配方没有卸载钩子，拒绝未纳入检查范围的额外删除动作。
        checkHooks(payload.path("hooks"));
        return new HelmUninstallManifest(versions, parse(payload.path("manifest").asString("")));
    }

    private static JsonNode decode(String value) {
        try {
            Base64.Decoder decoder = Base64.getDecoder();
            byte[] compressed = decoder.decode(decoder.decode(value));
            return decompress(compressed);
        } catch (IOException | RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "无法核实 Helm 发布记录，不能卸载", failure);
        }
    }

    /** 对解压后的发布大小设上限，防止异常历史耗尽预检进程内存。 */
    private static JsonNode decompress(byte[] compressed) throws IOException {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed))) {
            byte[] data = gzip.readNBytes(MAX_RELEASE_BYTES + 1);
            if (data.length > MAX_RELEASE_BYTES) {
                throw invalid();
            }
            return JSON.readTree(data);
        }
    }

    private static void checkHooks(JsonNode hooks) {
        if (hooks.isMissingNode() || hooks.isNull()) {
            return;
        }
        if (!hooks.isArray()) {
            throw invalid();
        }
        for (JsonNode hook : hooks) {
            JsonNode events = hook.path("events");
            if (!events.isArray() || events.isEmpty() || events.values().stream().anyMatch(
                    event -> !event.isString() || event.asString().endsWith("-delete"))) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "发布存在未核实的卸载钩子，不能卸载");
            }
        }
    }

    /** 与清单下发一样按 YAML 1.1 读取。拒绝重复键、空对象和资源列表，防止检查范围与实际删除范围不一致。 */
    private static List<JsonNode> parse(String manifest) {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setCodePointLimit(MAX_RELEASE_BYTES);
        List<JsonNode> result = new ArrayList<>();
        try {
            for (Object doc : new Yaml(new SafeConstructor(options)).loadAll(manifest)) {
                result.add(resource(doc));
            }
        } catch (RuntimeException failure) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, "无法核实 Helm 发布清单，不能卸载", failure);
        }
        if (result.isEmpty()) {
            throw invalid();
        }
        return result;
    }

    private static JsonNode resource(Object document) {
        if (!(document instanceof Map<?, ?>)) {
            throw invalid();
        }
        return JSON.valueToTree(document);
    }

    private static CloudPlatformException invalid() {
        return new CloudPlatformException(EnumResponseType.ERROR, "Helm 发布记录、状态或 Chart 不符，请核对后升级再预检");
    }
}
