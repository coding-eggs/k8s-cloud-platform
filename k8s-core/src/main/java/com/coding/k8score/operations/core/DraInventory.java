package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import java.util.*;

/** Node-local, exclusive devices from complete ResourceSlice pool generations. */
public final class DraInventory {
    public static final String PREFIX = com.coding.common.models.k8s.dto.GpuNamespaceQuota.RESOURCE_PREFIX;
    static final String NVIDIA = "gpu.nvidia.com";
    static final String WSL = "wsl.gpu.ackcp.cloud";
    private static final String MANAGER = "platform-gpu";
    private DraInventory() {}

    private static CustomResourceDefinitionContext api(String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder().withGroup("resource.k8s.io").withVersion("v1")
                .withKind(kind).withPlural(plural).withScope("Cluster").build();
    }

    public static void populate(KubernetesClient client, List<NodeDTO> nodes) {
        try {
            var slices = client.genericKubernetesResources(api("ResourceSlice","resourceslices"));
            if (slices == null) return;
            var result = slices.list();
            if (result != null) merge(nodes, result.getItems());
        } catch (KubernetesClientException error) {
            if (error.getCode() != 404 && error.getCode() != 403) throw error;
            for (var n : nodes) if (n.getGpu() != null)
                n.getGpu().getReasons().add("无法读取 resource.k8s.io/v1 ResourceSlice");
        }
    }

    private static Map<?,?> map(Object value) {
        return value instanceof Map<?,?> m ? m : Map.of();
    }

    private static Object attribute(Map<?,?> values, String driver, String name) {
        return values.containsKey(name) ? values.get(name) : values.get(driver + "/" + name);
    }

    private record Pool(String driver, String name) {}
    private record Generation(long id, int count, List<Map<?,?>> slices) {}

    static void merge(List<NodeDTO> nodes, List<GenericKubernetesResource> slices) {
        Map<String,NodeDTO> byName = new HashMap<>();
        nodes.forEach(n -> byName.put(n.getName(),n));
        var pools = new HashMap<Pool,Generation>();
        for (var slice : slices) {
            var spec = map(slice.getAdditionalProperties().get("spec"));
            if (!(spec.get("driver") instanceof String driver) || !(NVIDIA.equals(driver) || WSL.equals(driver))) continue;
            var pool = map(spec.get("pool"));
            if (!(pool.get("name") instanceof String name) || !(pool.get("generation") instanceof Number gen)
                    || !(pool.get("resourceSliceCount") instanceof Number size)) continue;
            var key = new Pool(driver,name);
            var current = pools.get(key);
            if (current == null || current.id < gen.longValue()) {
                current = new Generation(gen.longValue(),size.intValue(),new ArrayList<>());
                pools.put(key,current);
            }
            if (current.id == gen.longValue() && slice.getMetadata().getDeletionTimestamp() == null)
                current.slices.add(spec);
        }
        for (var entry : pools.entrySet()) {
            var generation = entry.getValue();
            if (generation.slices.size() != generation.count) continue;
            var seen = new HashSet<String>();
            for (var spec : generation.slices) {
                var node = byName.get(spec.get("nodeName"));
                if (node == null || !(spec.get("devices") instanceof List<?> devices)) continue;
                for (var value : devices) {
                    var device = map(value);
                    if (device.get("name") instanceof String name && seen.add(name))
                        observe(node,entry.getKey().driver,device);
                }
            }
        }
    }

    private static void observe(NodeDTO node, String driver, Map<?,?> device) {
        var attrs = map(device.get("attributes"));
        var type = map(attribute(attrs,driver,"type")).get("string");
        if (NVIDIA.equals(driver) && !"gpu".equals(type)) return;
        if (Boolean.TRUE.equals(device.get("allowMultipleAllocations")) || device.containsKey("consumesCounters")) return;
        var productValue = map(attribute(attrs,driver,"productName")).get("string");
        if (!(productValue instanceof String product) || !product.matches("[A-Za-z0-9][A-Za-z0-9 ._+()/:-]{0,126}")) return;
        var memory = map(attribute(map(device.get("capacity")),driver,"memory")).get("value");
        if (!(memory instanceof String amount)) return;
        long bytes = new Quantity(amount).getNumericalAmount().longValueExact();
        if (bytes <= 0) return;
        long gb = 1 + (bytes - 1) / (1L << 30);
        String slug = product.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("-+$","");
        String id = (WSL.equals(driver) ? "wsl-" : "") + slug;
        if (!id.endsWith("-" + gb + "gb")) id += "-" + gb + "gb";
        if (id.length() > 63) return;
        var gpu = node.getGpu();
        if (gpu == null) {
            gpu = new NodeGpuDTO();
            gpu.setObservedAt(java.time.Instant.now().toString());
            node.setGpu(gpu);
        }
        if (gpu.getResources().isEmpty()) {
            gpu.getReasons().clear();
            gpu.setDiscovery("REPORTED");
            gpu.setMode("WHOLE");
            gpu.setProduct(product);
            gpu.setSpecId(id);
            gpu.setNominalGb(gb);
            gpu.setMemoryMiB(bytes >> 20);
        } else if (!id.equals(gpu.getSpecId())) {
            gpu.setProduct("多规格 GPU");
            gpu.setSpecId(null);
            gpu.setMemoryMiB(null);
            gpu.setNominalGb(null);
        }
        var r = gpu.getResources().computeIfAbsent(PREFIX + id,k -> new NodeGpuDTO.Resource());
        if (r.getProduct()!=null && (!product.equals(r.getProduct()) || !driver.equals(r.getDriver()))) throw new IllegalStateException("DRA 规格名称冲突 " + id);
        r.setProduct(product);
        r.setDriver(driver);
        r.setMemoryMiB(bytes >> 20);
        r.setNominalGb(gb);
        r.setCapacity(Objects.requireNonNullElse(r.getCapacity(),0L)+1);
        boolean blocked = device.get("taints") instanceof List<?> ts && ts.stream()
                .anyMatch(t -> !"PreferNoSchedule".equals(map(t).get("effect")));
        r.setAllocatable(Objects.requireNonNullElse(r.getAllocatable(),0L)+(blocked?0:1));
    }

    static String expression(NodeGpuDTO.Resource r) {
        String driver = r.getDriver();
        if (!NVIDIA.equals(driver) && !WSL.equals(driver)) throw new IllegalArgumentException("未知 DRA 驱动");
        String attrs = "device.attributes['" + driver + "']";
        String memory = "device.capacity['" + driver + "'].memory";
        return "device.driver == '" + driver + "'"
                + (NVIDIA.equals(driver) ? " && " + attrs + ".type == 'gpu'" : "")
                + " && " + attrs + ".productName == '" + r.getProduct() + "'"
                + " && " + memory + ".compareTo(quantity('" + (r.getNominalGb()-1) + "Gi')) > 0"
                + " && " + memory + ".compareTo(quantity('" + r.getNominalGb() + "Gi')) <= 0";
    }

    public static void ensureClass(KubernetesClient client, String key, NodeGpuDTO.Resource resource) {
        if (!key.startsWith(PREFIX)) throw new IllegalArgumentException("仅支持 DRA 规格");
        String id = key.substring(PREFIX.length());
        var classes = client.genericKubernetesResources(api("DeviceClass","deviceclasses"));
        var current = classes.withName(id).get();
        var selectors = List.of(Map.of("cel", Map.of("expression",expression(resource))));
        if (current == null) {
            var desired = new io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder()
                    .withApiVersion("resource.k8s.io/v1").withKind("DeviceClass")
                    .withNewMetadata().withName(id).addToLabels("app.kubernetes.io/managed-by",MANAGER).endMetadata()
                    .addToAdditionalProperties("spec", Map.of("selectors",selectors)).build();
            try {
                classes.resource(desired).create();
                return;
            } catch (KubernetesClientException e) {
                if (e.getCode()!=409) throw e;
                current = classes.withName(id).get();
            }
        }
        if (current == null || current.getMetadata().getDeletionTimestamp()!=null
                || !MANAGER.equals(current.getMetadata().getLabels().get("app.kubernetes.io/managed-by"))
                || !Map.of("selectors",selectors).equals(current.getAdditionalProperties().get("spec")))
            throw new IllegalStateException("已有同名 DeviceClass 与平台规格冲突 " + id);
    }
}
