package com.coding.k8score.operations.core;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.models.k8s.dto.GpuDeviceClass.*;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import com.fasterxml.jackson.databind.JsonNode;
import io.fabric8.kubernetes.api.model.DeleteOptions;
import io.fabric8.kubernetes.api.model.DeleteOptionsBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.utils.Serialization;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Consumer;

/** 仅在预检及确认删除时实时读取，决不使用目录缓存或从请求接收清理范围。 */
public final class GpuDeviceClassCleanup {
    private static final String DRA = "/apis/resource.k8s.io/v1/";
    private static final String CORE = "/api/v1/";
    private static final String APPS = "/apis/apps/v1/";
    private static final String BATCH = "/apis/batch/v1/";
    private static final Map<String, String> WORKLOADS = Map.of(
            "Deployment", APPS + "deployments", "StatefulSet", APPS + "statefulsets",
            "DaemonSet", APPS + "daemonsets", "ReplicaSet", APPS + "replicasets",
            "ReplicationController", CORE + "replicationcontrollers", "PodTemplate", CORE + "podtemplates",
            "Job", BATCH + "jobs", "CronJob", BATCH + "cronjobs", "Pod", CORE + "pods");

    private final KubernetesClient client;
    private final String id;
    private final String key;
    private final List<Dependency> dependencies = new ArrayList<>();
    private final List<String> errors = new ArrayList<>();

    private GpuDeviceClassCleanup(KubernetesClient client, String id) {
        GpuDeviceClassOperations.validateId(id);
        this.client = client;
        this.id = id;
        this.key = DraInventory.PREFIX + id;
    }

    /**
     * 检查设备类的清理条件。
     *
     * @param client 访问目标集群的客户端
     * @param id 待核对归属及引用关系的 GPU 规格标识，同时用作 DeviceClass 名称
     */
    public static Check check(KubernetesClient client, String id) {
        return new GpuDeviceClassCleanup(client, id).inspect();
    }

    /**
     * 执行设备类清理。
     *
     * @param client 访问目标集群的客户端
     * @param command 包含规格标识及上次检查取得的 UID 和资源版本，删除前须再次核对
     */
    public static void delete(KubernetesClient client, Delete command) {
        if (blank(command.uid()) || blank(command.resourceVersion())) {
            throw new BusinessValidationException("请先检查清理依赖");
        }
        Check now = check(client, command.specId());
        if (!now.allowed()) {
            throw new BusinessValidationException("仍有依赖或检查未通过，请重新检查清理条件");
        }
        if (!command.uid().equals(now.uid()) || !command.resourceVersion().equals(now.resourceVersion())) {
            throw new BusinessValidationException("DeviceClass 已变化，请重新检查后再删除");
        }
        DeleteOptions options = new DeleteOptionsBuilder().withPropagationPolicy("Orphan").withNewPreconditions()
                .withUid(now.uid()).withResourceVersion(now.resourceVersion()).endPreconditions().build();
        client.raw(DRA + "deviceclasses/" + command.specId(), "DELETE", options);
    }

    /** 在设备类清理前核查资源归属和引用。 */
    private Check inspect() {
        GenericKubernetesResource actual =
                client.genericKubernetesResources(DraInventory.api("DeviceClass", "deviceclasses")).withName(id).get();
        // 先从线上 DeviceClass 严格还原历史规格，无法确认平台归属和选择器时停止清理。
        NodeGpuDTO.Resource spec = GpuDeviceClassOperations.historicalSpec(actual);
        if (spec == null || !id.equals(actual.getMetadata().getName())) {
            throw new BusinessValidationException("DeviceClass 已不存在、正在删除或不符合平台管理条件，请刷新目录");
        }
        ObjectMeta meta = actual.getMetadata();
        if (blank(meta.getUid()) || blank(meta.getResourceVersion())) {
            throw new BusinessValidationException("无法确认 DeviceClass 版本，请刷新目录");
        }

        // 配额中只要仍有规格键就算引用，即使该键的上限已经设为零。
        scan("ResourceQuota", CORE + "resourcequotas", this::quota);
        // 直接申请从 spec 中检查设备类引用，避免遗漏已经独立创建的申请。
        scan("ResourceClaim", DRA + "resourceclaims", item -> claim("ResourceClaim", item, item.path("spec")));
        // 申请模板比直接申请多一层 spec，需进入模板声明的申请内容。
        scan("ResourceClaimTemplate", DRA + "resourceclaimtemplates",
                item -> claim("ResourceClaimTemplate", item, item.at("/spec/spec")));
        // 再检查工作负载和 Pod 模板，覆盖还未生成设备申请的引用。
        WORKLOADS.forEach((kind, path) -> scan(kind, path, item -> workload(kind, item)));
        // 最后检查原始上报。即使节点已离线、不可调度或池仍在换代，也不能误删仍有设备的规格。
        Map<String, Pool> pools = new HashMap<>();
        scan("ResourceSlice", DRA + "resourceslices", item -> slice(item, pools));
        pools.forEach((name, pool) -> {
            if (pool.count() != pool.expected()) {
                errors.add("设备池 " + name + " 尚未上报完整的 ResourceSlice，请稍后重试");
            }
        });
        dependencies.sort(Comparator.comparing(Dependency::kind)
                .thenComparing(Dependency::namespace).thenComparing(Dependency::name));
        return new Check(meta.getUid(), meta.getResourceVersion(), dependencies, errors);
    }

    private static boolean blank(String value) { return value == null || value.isBlank(); }

    // 分页读取 Kubernetes 内置资源，不向前端返回 Pod 模板、环境变量或凭据。
    private void scan(String kind, String path, Consumer<JsonNode> visitor) {
        try {
            String token = "";
            HashSet<String> seen = new HashSet<String>();
            do {
                String url = path + "?limit=250" + (token.isEmpty() ? "" :
                        "&continue=" + URLEncoder.encode(token, StandardCharsets.UTF_8));
                JsonNode page = Serialization.jsonMapper().readTree(client.raw(url));
                // 检查每个对象后才推进分页，重复游标和缺失身份均视为依赖检查不完整。
                token = visitPage(page, visitor, seen);
            } while (!token.isEmpty());
        } catch (KubernetesClientException e) {
            errors.add(kind + (e.getCode() == 403 ? " 缺少跨命名空间读取权限" : " 查询失败，请检查集群连接和 API 支持情况"));
        } catch (IOException | RuntimeException e) {
            errors.add(kind + " 返回的数据不完整，无法确认是否有依赖");
        }
    }

    /** 按返回顺序检查本页依赖，保留已访问的结果，遇到不完整对象时立即中止。 */
    private static String visitPage(JsonNode page, Consumer<JsonNode> visitor, Set<String> seen) {
        if (page == null || !page.path("items").isArray()) {
            throw new IllegalArgumentException();
        }
        for (JsonNode item : page.path("items")) {
            if (item.at("/metadata/name").asText("").isBlank()) {
                throw new IllegalArgumentException();
            }
            visitor.accept(item);
        }
        String token = page.at("/metadata/continue").asText("");
        if (!seen.add(token)) {
            throw new IllegalArgumentException();
        }
        return token;
    }

    private void add(String kind, JsonNode item, String node, String reason) {
        dependencies.add(new Dependency(kind, item.at("/metadata/namespace").asText(""),
                item.at("/metadata/name").asText(), node, reason));
    }

    private void quota(JsonNode item) {
        JsonNode hard = item.at("/spec/hard");
        for (String quotaKey : List.of("requests." + key, key, id + ".deviceclass.resource.k8s.io/devices")) {
            if (hard.has(quotaKey)) {
                add("ResourceQuota", item, null, "配额上限 " + hard.path(quotaKey).asText() + "，仍保留规格引用");
                return;
            }
        }
    }

    private void claim(String kind, JsonNode item, JsonNode spec) {
        if (!spec.isObject()) {
            throw new IllegalArgumentException();
        }
        for (JsonNode name : spec.path("devices").path("requests").findValues("deviceClassName")) {
            if (id.equals(name.asText())) {
                add(kind, item, null, "设备请求引用了此规格");
                return;
            }
        }
    }

    /** 检查工作负载对设备资源的引用。 */
    private void workload(String kind, JsonNode item) {
        if ("Pod".equals(kind) && Set.of("Succeeded", "Failed").contains(item.at("/status/phase").asText())) {
            return;
        }
        JsonNode template = switch (kind) {
            case "Pod" -> item;
            case "PodTemplate" -> item.path("template");
            case "CronJob" -> item.at("/spec/jobTemplate/spec/template");
            default -> item.at("/spec/template");
        };
        if (!template.isObject() && "ReplicationController".equals(kind)) {
            return;
        }
        JsonNode spec = template.path("spec");
        if (!spec.isObject()) {
            throw new IllegalArgumentException();
        }
        boolean uses = id.equals(template.at("/metadata/labels").path(GpuQuotaRules.SPEC_LABEL).asText())
                || references(spec.path("resources"));
        for (String containers : List.of("containers", "initContainers", "ephemeralContainers")) {
            for (JsonNode container : spec.path(containers)) {
                uses |= references(container.path("resources"));
            }
        }
        if (uses) {
            add(kind, item, spec.path("nodeName").asText(null),
                    "Pod".equals(kind) ? "Pod 尚未结束" : "Pod 模板仍引用此规格");
        }
    }

    private boolean references(JsonNode resources) {
        return resources.path("requests").has(key) || resources.path("limits").has(key);
    }

    private static JsonNode attribute(JsonNode values, String name) {
        return values.has(name) ? values.path(name) : values.path(DraInventory.NVIDIA + "/" + name);
    }

    /**
     * 清理检查时核对同代切片是否齐全所需的计数。
     *
     * @param generation 资源池代次
     * @param expected 声明的切片总数
     * @param count 实际统计的切片数
     */
    private record Pool(long generation, int expected, int count) {}

    /** 核对设备切片的驱动和资源池信息，收集清理判断所需的证据。 */
    private void slice(JsonNode item, Map<String, Pool> pools) {
        JsonNode spec = item.path("spec");
        if (spec.path("driver").asText().isBlank()) {
            throw new IllegalArgumentException();
        }
        if (!DraInventory.NVIDIA.equals(spec.path("driver").asText())) {
            return;
        }
        JsonNode pool = spec.path("pool");
        String name = pool.path("name").asText();
        long generation = pool.path("generation").asLong(-1L);
        int expected = pool.path("resourceSliceCount").asInt();
        if (name.isBlank() || generation < 0 || expected < 1) {
            throw new IllegalArgumentException();
        }
        Pool current = pools.get(name);
        if (current == null || current.generation() < generation) {
            pools.put(name, new Pool(generation, expected, 1));
        }
        else if (current.generation() == generation) {
            if (expected != current.expected()) {
                throw new IllegalArgumentException();
            }
            pools.put(name, new Pool(generation, expected, current.count() + 1));
        }
        for (JsonNode device : spec.path("devices")) {
            JsonNode attributes = device.path("attributes");
            if (!"gpu".equals(attribute(attributes, "type").path("string").asText())) {
                continue;
            }
            String product = attribute(attributes, "productName").path("string").asText();
            if (product.isBlank()) {
                throw new IllegalArgumentException();
            }
            String memory = attribute(device.path("capacity"), "memory").path("value").asText();
            if (memory.isEmpty()) {
                throw new IllegalArgumentException();
            }
            long bytes = new Quantity(memory).getNumericalAmount().longValueExact();
            if (bytes <= 0) {
                throw new IllegalArgumentException();
            }
            long gb = 1 + (bytes - 1) / (1L << 30);
            if (id.equals(DraInventory.specId(product, gb))) {
                add("ResourceSlice", item, spec.path("nodeName").asText(null),
                        "仍有设备上报：" + device.path("name").asText());
            }
        }
    }
}
