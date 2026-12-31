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

    /** 构造集群级 resource.k8s.io/v1 资源的操作上下文。 */
    static CustomResourceDefinitionContext api(String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder().withGroup("resource.k8s.io").withVersion("v1")
                .withKind(kind).withPlural(plural).withScope("Cluster").build();
    }

    /**
     * 读取集群的 ResourceSlice，按节点名将 NVIDIA DRA 设备信息合并到传入的节点对象中。
     *
     * @param client 目标集群的 Kubernetes 客户端
     * @param nodes 待补充 GPU 信息的节点列表
     * @return 列表读取完整并完成合并时返回 {@code true}，即使没有匹配的设备；
     *         无法获取操作对象、响应缺失、仍有下一页或收到 403、404 时返回 {@code false}
     * @throws KubernetesClientException 集群请求发生 403、404 以外的错误时原样抛出
     */
    public static boolean populate(KubernetesClient client, List<NodeDTO> nodes) {
        try {
            // 使用集群级 ResourceSlice 资源入口，一次读取后按节点名关联设备。
            MixedOperation<GenericKubernetesResource,
                    GenericKubernetesResourceList, Resource<GenericKubernetesResource>> slices =
                    client.genericKubernetesResources(api("ResourceSlice","resourceslices"));
            if (slices == null) {
                return false;
            }
            GenericKubernetesResourceList result = slices.list();
            // 非空的 continue 令牌表示还有下一页。仅凭当前页无法判断资源池最新一代的切片是否齐全。
            if (result == null || result.getItems() == null || result.getMetadata() != null
                    && result.getMetadata().getContinue() != null && !result.getMetadata().getContinue().isBlank()) {
                return false;
            }
            // 列表完整后再按资源池代次筛选设备，合并完成不代表每个池都已上报齐全。
            merge(nodes, result.getItems());
            return true;
        } catch (KubernetesClientException error) {
            // 仅对无权访问或资源不存在的情况降级，在已有 GPU 信息的节点上记录读取失败原因。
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
            // 存在下一页时不能把本页当作完整设备清单，详情状态需要体现这次读取不完整。
            if (result == null || result.getItems() == null || result.getMetadata() != null
                    && result.getMetadata().getContinue() != null && !result.getMetadata().getContinue().isBlank()) {
                state = "INCOMPLETE";
            } else {
                // 同一次合并既补充节点整卡统计，也保留本节点的切片和设备明细。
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

    /** 优先读取不带前缀的属性；只有对应键不存在时才查找带驱动名的键。 */
    private static Object attribute(Map<?,?> values, String driver, String name) {
        return values.containsKey(name) ? values.get(name) : values.get(driver + "/" + name);
    }

    /**
     * 同一驱动下按名称区分的设备资源池。
     *
     * @param driver 资源驱动名称
     * @param name 驱动下的资源池名称
     */
    private record Pool(String driver, String name) {}
    /**
     * 同一资源池某一代的声明切片数与已收集切片。
     *
     * @param id 资源池代次
     * @param count 该代声明的切片总数
     * @param slices 已收集的该代切片
     */
    private record Generation(long id, int count, List<GenericKubernetesResource> slices) {}

    /** 按驱动和资源池分组，使用最新一代未删除的切片核对完整性，再汇总节点设备。 */
    static void merge(List<NodeDTO> nodes, List<GenericKubernetesResource> slices) {
        merge(nodes, slices, null);
    }

    /** 仅汇总每个资源池最新一代的有效设备，详情模式还记录切片完整性。 */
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
            // 更高代次出现后重新收集切片，不能用上一代的切片补足新一代的数量。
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
            // 详情请求仍展示不完整切片，但其中的设备不计入节点可分配量。
            if (!complete && detail == null) {
                continue;
            }
            Set<String> seen = new HashSet<>();
            for (GenericKubernetesResource slice : generation.slices) {
                // 同一代共享去重集合，详情可展示未收齐的资源池，供给只统计完整代次。
                mergeSlice(slice, entry.getKey(), generation, byName, seen, detail);
            }
        }
    }

    /** 忽略未列出的节点，按切片顺序登记设备并按需构造明细。 */
    private static void mergeSlice(GenericKubernetesResource slice, Pool pool, Generation generation,
                                   Map<String, NodeDTO> byName, Set<String> seen, List<DraView.Slice> detail) {
        boolean complete = generation.slices.size() == generation.count;
        Map<?, ?> spec = map(slice.getAdditionalProperties().get("spec"));
        NodeDTO node = byName.get(spec.get("nodeName"));
        if (node == null) {
            return;
        }
        List<?> devices = spec.get("devices") instanceof List<?> list ? list : List.of();
        ArrayList<DraView.Device> rows = detail == null ? null : new ArrayList<>();
        String driver = pool.driver;
        for (Object value : devices) {
            Map<?, ?> device = map(value);
            // 同一资源池的多张切片可能包含同名设备，本代只计一次。
            if (!(device.get("name") instanceof String name) || !seen.add(name)) {
                continue;
            }
            // 不完整的池只标记设备状态，不能用已经收到的部分切片增加节点容量。
            String state = complete ? observe(node, driver, device) : "INCOMPLETE";
            if (rows != null) {
                Map<?, ?> attrs = map(device.get("attributes"));
                // 详情保留设备原始属性和容量值，同时展示该设备是否计入供给。
                rows.add(new DraView.Device(name, stringAttribute(attrs, driver, "type"),
                        stringAttribute(attrs, driver, "productName"), stringAttribute(attrs, driver, "uuid"),
                        Objects.toString(map(attribute(map(device.get("capacity")),driver,"memory")).get("value"), null), state));
            }
        }
        if (detail != null) {
            detail.add(new DraView.Slice(slice.getMetadata().getName(), driver, pool.name,
                    generation.id, generation.slices.size(), generation.count, rows));
        }
    }

    private static String stringAttribute(Map<?,?> attrs, String driver, String key) {
        return map(attribute(attrs, driver, key)).get("string") instanceof String value ? value : null;
    }

    /**
     * 仅将满足整卡条件的设备计入节点容量，返回设备在详情中的分类状态。
     *
     * @param node 接收设备统计的节点
     * @param driver 设备所属驱动
     * @param device 切片中单个设备的原始字段
     * @return EXCLUDED 表示未计入容量，TAINTED 表示只计容量，WHOLE 表示同时计入可分配量
     * @throws IllegalStateException 同一规格标识对应不同产品或驱动时抛出
     */
    private static String observe(NodeDTO node, String driver, Map<?,?> device) {
        Map<?, ?> attrs = map(device.get("attributes"));
        // 属性优先按短名称读取，只有缺少该键时才回退到驱动限定名。
        Object type = map(attribute(attrs,driver,"type")).get("string");
        if (!"gpu".equals(type)) {
            return "EXCLUDED";
        }
        // 只统计独占整卡，支持多次分配或消耗共享计数器的设备不计入。
        if (Boolean.TRUE.equals(device.get("allowMultipleAllocations")) || device.containsKey("consumesCounters")) {
            return "EXCLUDED";
        }
        // 产品名参与生成规格标识，缺失或格式不支持时该设备不计入整卡容量。
        Object productValue = map(attribute(attrs,driver,"productName")).get("string");
        if (!(productValue instanceof String product) || !product.matches("[A-Za-z0-9][A-Za-z0-9 ._+()/:-]{0,126}")) {
            return "EXCLUDED";
        }
        // 显存从容量字段的 value 读取，后续按 Kubernetes 数量格式解析为整数字节。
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
        // 显存按 GiB 向上取整，与设备选择表达式的左开右闭区间一致。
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
        // 第一种规格提供节点摘要；出现不同规格时清空单一规格的显存和标识。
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
        // PreferNoSchedule 只表达偏好，其他污点仍计入总容量但不增加可分配数量。
        boolean blocked = device.get("taints") instanceof List<?> ts && ts.stream()
                .anyMatch(t -> !"PreferNoSchedule".equals(map(t).get("effect")));
        r.setAllocatable(Objects.requireNonNullElse(r.getAllocatable(),0L)+(blocked?0:1));
        return blocked ? "TAINTED" : "WHOLE";
    }

    /** 将产品名规范化为小写短横线形式，按需补齐标称显存后缀。 */
    static String specId(String product, long gb) {
        String slug = product.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+","-").replaceAll("-+$","");
        String suffix = "-" + gb + "gb";
        return slug.endsWith(suffix) ? slug : slug + suffix;
    }

    /** 按驱动、产品和显存区间生成设备选择表达式，显存下界不含、上界包含。 */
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

    /** 同名设备类不符合当前平台管理或规格要求时报告的冲突。 */
    public static final class ClassConflict extends IllegalStateException {
        /**
         * 同名 DeviceClass 不归平台管理、正在删除或规格不匹配时，用设备类名标识无法复用的对象。
         *
         * @param id 去掉 DRA 资源键前缀后的 DeviceClass 名称
         */
        public ClassConflict(String id) { super("已有同名 DeviceClass 与平台规格冲突 " + id); }
    }

    /** 通过 managed-by 标签识别平台管理的设备类。 */
    static boolean managed(GenericKubernetesResource current) {
        return current != null && current.getMetadata() != null
                && MANAGER.equals(current.getMetadata().getLabels().get("app.kubernetes.io/managed-by"));
    }

    /** 仅复用平台管理、未进入删除流程且 spec 与目标一致的设备类。 */
    static boolean matchesClass(GenericKubernetesResource current, NodeGpuDTO.Resource resource) {
        if (!managed(current) || current.getMetadata().getDeletionTimestamp() != null) {
            return false;
        }
        return desiredClass(current.getMetadata().getName(), resource).get("spec").equals(current.get("spec"));
    }

    /** 区分清单不可读、类不存在与同名配置冲突，只有已匹配的类标记为 READY。 */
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

    /** 按名称索引 DeviceClass。读取失败或结果还有下一页时返回 null，不能据此判定某个类不存在。 */
    static Map<String, GenericKubernetesResource> readClasses(KubernetesClient client) {
        try {
            GenericKubernetesResourceList list =
                    client.genericKubernetesResources(api("DeviceClass", "deviceclasses")).list();
            // 无法看全切片时返回 null，与成功读取但没有切片区分。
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

    /** 按平台管理标记和设备选择条件生成待创建的 DeviceClass。 */
    static GenericKubernetesResource desiredClass(String id, NodeGpuDTO.Resource resource) {
        List<Map<String, Map<String, String>>> selectors =
                List.of(Map.of("cel", Map.of("expression", expression(resource))));
        return new GenericKubernetesResourceBuilder()
                .withApiVersion("resource.k8s.io/v1").withKind("DeviceClass")
                .withNewMetadata().withName(id).addToLabels("app.kubernetes.io/managed-by",MANAGER).endMetadata()
                .addToAdditionalProperties("spec", Map.of("selectors", selectors)).build();
    }

    /**
     * 缺少设备类时尝试创建。若并发创建返回 409，重新读取并校验同名对象，不覆盖已有配置。
     *
     * @param client 访问目标集群的客户端
     * @param key 带 DRA 前缀的资源键
     * @param resource 用于构造设备选择条件的规格
     * @throws IllegalArgumentException 资源键没有 DRA 前缀时抛出
     * @throws ClassConflict 已有对象不满足平台管理及规格匹配条件时抛出
     */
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
                // 仅在并发创建冲突时重新读取同名对象，其他错误直接交给调用方。
                if (e.getCode()!=409) {
                    throw e;
                }
                current = classes.withName(id).get();
            }
        }
        // 已有对象和并发创建的同名对象都必须匹配平台归属及完整规格，不自动覆盖冲突。
        if (!matchesClass(current, resource)) {
            throw new ClassConflict(id);
        }
    }
}
