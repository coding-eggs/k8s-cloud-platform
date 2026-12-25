package com.coding.k8score.operations.core;

import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.DraView;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.NodeGpuDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceBuilder;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import java.time.Instant;
import java.util.*;

/** Node-local, exclusive devices from complete ResourceSlice pool generations. */
public final class DraInventory {
    public static final String PREFIX = GpuNamespaceQuota.RESOURCE_PREFIX;
    static final String NVIDIA = "gpu.nvidia.com";
    private static final String MANAGER = "platform-gpu";
    private DraInventory() {}

    static CustomResourceDefinitionContext api(String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder().withGroup("resource.k8s.io").withVersion("v1")
                .withKind(kind).withPlural(plural).withScope("Cluster").build();
    }

    public static boolean populate(KubernetesClient client, List<NodeDTO> nodes) {
        try {
            MixedOperation<GenericKubernetesResource,
                    GenericKubernetesResourceList, Resource<GenericKubernetesResource>> slices =
                    client.genericKubernetesResources(api("ResourceSlice","resourceslices"));
            if (slices == null) {
                return false;
            }
            GenericKubernetesResourceList result = slices.list();
            if (result == null || result.getItems() == null || result.getMetadata() != null
                    && result.getMetadata().getContinue() != null && !result.getMetadata().getContinue().isBlank()) {
                return false;
            }
            merge(nodes, result.getItems());
            return true;
        } catch (KubernetesClientException error) {
            if (error.getCode() != 404 && error.getCode() != 403) {
                throw error;
            }
            for (NodeDTO n : nodes) {
                if (n.getGpu() != null) {
                    n.getGpu().getReasons().add("无法读取 resource.k8s.io/v1 ResourceSlice");
                }
            }
            return false;
        }
    }

    /** 单节点读取复用同一份 ResourceSlice，避免节点详情和设备表各做一次全群查询。 */
    public static void populateDetail(KubernetesClient client, NodeDTO node) {
        ArrayList<DraView.Slice> items = new ArrayList<DraView.Slice>();
        String state = "READY";
        try {
            GenericKubernetesResourceList result =
                    client.genericKubernetesResources(api("ResourceSlice","resourceslices")).list();
            if (result == null || result.getItems() == null || result.getMetadata() != null
                    && result.getMetadata().getContinue() != null && !result.getMetadata().getContinue().isBlank()) {
                state = "INCOMPLETE";
            } else {
                merge(List.of(node), result.getItems(), items);
                items.sort(Comparator.comparing(DraView.Slice::pool).thenComparing(DraView.Slice::name));
            }
        } catch (KubernetesClientException e) {
            state = switch (e.getCode()) {
                case 403 -> "FORBIDDEN";
                case 404 -> "UNSUPPORTED";
                default -> "UNKNOWN";
            };
        }
        if (!"READY".equals(state) && node.getGpu() != null) {
            node.getGpu().getReasons().add("无法完整读取 resource.k8s.io/v1 ResourceSlice");
        }
        node.setResourceSlices(new DraView.Slices(state, items));
    }

    private static Map<?,?> map(Object value) {
        return value instanceof Map<?,?> m ? m : Map.of();
    }

    private static Object attribute(Map<?,?> values, String driver, String name) {
        return values.containsKey(name) ? values.get(name) : values.get(driver + "/" + name);
    }

    private record Pool(String driver, String name) {}
    private record Generation(long id, int count, List<GenericKubernetesResource> slices) {}

    static void merge(List<NodeDTO> nodes, List<GenericKubernetesResource> slices) {
        merge(nodes, slices, null);
    }

    private static void merge(List<NodeDTO> nodes, List<GenericKubernetesResource> slices, List<DraView.Slice> detail) {
        Map<String,NodeDTO> byName = new HashMap<>();
        nodes.forEach(n -> byName.put(n.getName(),n));
        HashMap<Pool, Generation> pools = new HashMap<Pool,Generation>();
        for (GenericKubernetesResource slice : slices) {
            Map<?, ?> spec = map(slice.getAdditionalProperties().get("spec"));
            if (!(spec.get("driver") instanceof String driver) || !NVIDIA.equals(driver)) {
                continue;
            }
            Map<?, ?> pool = map(spec.get("pool"));
            if (!(pool.get("name") instanceof String name) || !(pool.get("generation") instanceof Number gen)
                    || !(pool.get("resourceSliceCount") instanceof Number size)) {
                continue;
            }
            Pool key = new Pool(driver,name);
            Generation current = pools.get(key);
            if (current == null || current.id < gen.longValue()) {
                current = new Generation(gen.longValue(),size.intValue(),new ArrayList<>());
                pools.put(key,current);
            }
            if (current.id == gen.longValue() && slice.getMetadata().getDeletionTimestamp() == null) {
                current.slices.add(slice);
            }
        }
        for (Map.Entry<Pool, Generation> entry : pools.entrySet()) {
            Generation generation = entry.getValue();
            boolean complete = generation.slices.size() == generation.count;
            if (!complete && detail == null) {
                continue;
            }
            HashSet<String> seen = new HashSet<String>();
            for (GenericKubernetesResource slice : generation.slices) {
                Map<?, ?> spec = map(slice.getAdditionalProperties().get("spec"));
                NodeDTO node = byName.get(spec.get("nodeName"));
                if (node == null) {
                    continue;
                }
                List<? extends Object> devices = spec.get("devices") instanceof List<?> list ? list : List.of();
                ArrayList<DraView.Device> rows = detail == null ? null : new ArrayList<DraView.Device>();
                String driver = entry.getKey().driver;
                for (Object value : devices) {
                    Map<?, ?> device = map(value);
                    if (!(device.get("name") instanceof String name) || !seen.add(name)) {
                        continue;
                    }
                    String state = complete ? observe(node, driver, device) : "INCOMPLETE";
                    if (rows != null) {
                        Map<?, ?> attrs = map(device.get("attributes"));
                        rows.add(new DraView.Device(name, stringAttribute(attrs, driver, "type"),
                                stringAttribute(attrs, driver, "productName"), stringAttribute(attrs, driver, "uuid"),
                                Objects.toString(map(attribute(map(device.get("capacity")),driver,"memory")).get("value"), null), state));
                    }
                }
                if (detail != null) {
                    detail.add(new DraView.Slice(slice.getMetadata().getName(), driver, entry.getKey().name,
                            generation.id, generation.slices.size(), generation.count, rows));
                }
            }
        }
    }

    private static String stringAttribute(Map<?,?> attrs, String driver, String key) {
        return map(attribute(attrs, driver, key)).get("string") instanceof String value ? value : null;
    }

    private static String observe(NodeDTO node, String driver, Map<?,?> device) {
        Map<?, ?> attrs = map(device.get("attributes"));
        Object type = map(attribute(attrs,driver,"type")).get("string");
        if (!"gpu".equals(type)) {
            return "EXCLUDED";
        }
        if (Boolean.TRUE.equals(device.get("allowMultipleAllocations")) || device.containsKey("consumesCounters")) {
            return "EXCLUDED";
        }
        Object productValue = map(attribute(attrs,driver,"productName")).get("string");
        if (!(productValue instanceof String product) || !product.matches("[A-Za-z0-9][A-Za-z0-9 ._+()/:-]{0,126}")) {
            return "EXCLUDED";
        }
        Object memory = map(attribute(map(device.get("capacity")),driver,"memory")).get("value");
        if (!(memory instanceof String amount)) {
            return "EXCLUDED";
        }
        long bytes;
        try {
            bytes = new Quantity(amount).getNumericalAmount().longValueExact();
        } catch (IllegalArgumentException | ArithmeticException invalid) {
            return "EXCLUDED";
        }
        if (bytes <= 0) {
            return "EXCLUDED";
        }
        long gb = 1 + (bytes - 1) / (1L << 30);
        String id = specId(product, gb);
        if (id.length() > 63) {
            return "EXCLUDED";
        }
        NodeGpuDTO gpu = node.getGpu();
        if (gpu == null) {
            gpu = new NodeGpuDTO();
            gpu.setObservedAt(Instant.now().toString());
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
        NodeGpuDTO.Resource r = gpu.getResources().computeIfAbsent(PREFIX + id,k -> new NodeGpuDTO.Resource());
        if (r.getProduct()!=null && (!product.equals(r.getProduct()) || !driver.equals(r.getDriver()))) {
            throw new IllegalStateException("DRA 规格名称冲突 " + id);
        }
        r.setProduct(product);
        r.setDriver(driver);
        r.setMemoryMiB(bytes >> 20);
        r.setNominalGb(gb);
        r.setCapacity(Objects.requireNonNullElse(r.getCapacity(),0L)+1);
        boolean blocked = device.get("taints") instanceof List<?> ts && ts.stream()
                .anyMatch(t -> !"PreferNoSchedule".equals(map(t).get("effect")));
        r.setAllocatable(Objects.requireNonNullElse(r.getAllocatable(),0L)+(blocked?0:1));
        return blocked ? "TAINTED" : "WHOLE";
    }

    static String specId(String product, long gb) {
        String slug = product.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("-+$","");
        String suffix = "-" + gb + "gb";
        return slug.endsWith(suffix) ? slug : slug + suffix;
    }

    static String expression(NodeGpuDTO.Resource r) {
        String driver = r.getDriver();
        if (!NVIDIA.equals(driver)) {
            throw new IllegalArgumentException("未知 DRA 驱动");
        }
        String attrs = "device.attributes['" + driver + "']";
        String memory = "device.capacity['" + driver + "'].memory";
        return "device.driver == '" + driver + "'"
                + " && " + attrs + ".type == 'gpu'"
                + " && " + attrs + ".productName == '" + r.getProduct() + "'"
                + " && " + memory + ".compareTo(quantity('" + (r.getNominalGb()-1) + "Gi')) > 0"
                + " && " + memory + ".compareTo(quantity('" + r.getNominalGb() + "Gi')) <= 0";
    }

    public static final class ClassConflict extends IllegalStateException {
        public ClassConflict(String id) { super("已有同名 DeviceClass 与平台规格冲突 " + id); }
    }

    static boolean managed(GenericKubernetesResource current) {
        return current != null && current.getMetadata() != null
                && MANAGER.equals(current.getMetadata().getLabels().get("app.kubernetes.io/managed-by"));
    }

    static boolean matchesClass(GenericKubernetesResource current, NodeGpuDTO.Resource resource) {
        if (!managed(current) || current.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        return desiredClass(current.getMetadata().getName(), resource).get("spec").equals(current.get("spec"));
    }

    static String classState(Map<String, GenericKubernetesResource> classes, String id, NodeGpuDTO.Resource spec) {
        if (classes == null) {
            return "CLASS_UNKNOWN";
        }
        GenericKubernetesResource actual = classes.get(id);
        if (actual == null) {
            return "CLASS_MISSING";
        }
        return matchesClass(actual, spec) ? "READY" : "CLASS_CONFLICT";
    }

    static Map<String, GenericKubernetesResource> readClasses(KubernetesClient client) {
        try {
            GenericKubernetesResourceList list =
                    client.genericKubernetesResources(api("DeviceClass", "deviceclasses")).list();
            if (list == null || list.getItems() == null || list.getMetadata() != null
                    && list.getMetadata().getContinue() != null && !list.getMetadata().getContinue().isBlank()) {
                return null;
            }
            HashMap<String, GenericKubernetesResource> result = new HashMap<String, GenericKubernetesResource>();
            for (GenericKubernetesResource item : list.getItems()) {
                result.put(item.getMetadata().getName(), item);
            }
            return result;
        } catch (KubernetesClientException unavailable) {
            return null;
        }
    }

    static GenericKubernetesResource desiredClass(String id, NodeGpuDTO.Resource resource) {
        List<Map<String, Map<String, String>>> selectors =
                List.of(Map.of("cel", Map.of("expression", expression(resource))));
        return new GenericKubernetesResourceBuilder()
                .withApiVersion("resource.k8s.io/v1").withKind("DeviceClass")
                .withNewMetadata().withName(id).addToLabels("app.kubernetes.io/managed-by",MANAGER).endMetadata()
                .addToAdditionalProperties("spec", Map.of("selectors", selectors)).build();
    }

    public static void ensureClass(KubernetesClient client, String key, NodeGpuDTO.Resource resource) {
        if (!key.startsWith(PREFIX)) {
            throw new IllegalArgumentException("仅支持 DRA 规格");
        }
        String id = key.substring(PREFIX.length());
        MixedOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> classes =
                client.genericKubernetesResources(api("DeviceClass","deviceclasses"));
        GenericKubernetesResource current = classes.withName(id).get();
        if (current == null) {
            GenericKubernetesResource desired = desiredClass(id, resource);
            try {
                classes.resource(desired).create();
                return;
            } catch (KubernetesClientException e) {
                if (e.getCode()!=409) {
                    throw e;
                }
                current = classes.withName(id).get();
            }
        }
        if (!matchesClass(current, resource)) {
            throw new ClassConflict(id);
        }
    }
}
