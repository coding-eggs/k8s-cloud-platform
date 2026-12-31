package com.coding.platformapi.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.common.models.k8s.dto.StorageClassDTO;
import com.coding.platformapi.k8s.K8sClient;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 同一行的三个表单字段对应不同 Chart 的实际 values 路径。
 *
 * @param release Helm 发布名称
 * @param name 监控组件名称
 * @param prefix 组件在 values 中的路径前缀
 * @param storage 存储配置的相对路径
 * @param size 默认存储容量
 */
public record MonitoringStorage(String release, String name, String prefix, String storage, String size) {
    static final String HOSTNAME = "kubernetes.io/hostname";
    private static final Pattern CAPACITY = Pattern.compile("[1-9][0-9]*(?:\\.[0-9]+)?(?:Ki|Mi|Gi|Ti|Pi|Ei|k|M|G|T|P|E)");
    private static final List<MonitoringStorage> VOLUMES = List.of(
            new MonitoringStorage("platform-kps", "Prometheus", "prometheus.prometheusSpec",
                    "storageSpec.volumeClaimTemplate.spec", "50Gi"),
            new MonitoringStorage("platform-kps", "Alertmanager", "alertmanager.alertmanagerSpec",
                    "storage.volumeClaimTemplate.spec", "10Gi"),
            new MonitoringStorage("platform-thanos", "Thanos Receive", "receive", "persistence", "10Gi"),
            new MonitoringStorage("platform-thanos", "Thanos StoreGateway", "storegateway", "persistence", "10Gi"),
            new MonitoringStorage("platform-thanos", "Thanos Compactor", "compactor", "persistence", "10Gi"));

    String storageClassKey() {
        return prefix + "." + storage + (storage.equals("persistence") ? ".storageClass" : ".storageClassName");
    }

    String sizeKey() {
        return prefix + "." + storage + (storage.equals("persistence") ? ".size" : ".resources.requests.storage");
    }

    String nodeKey() {
        return prefix + ".nodeSelector";
    }

    /**
     * 按监控卷声明顺序追加存储类、容量和节点三个字段，保持安装表单与存储校验使用相同路径。
     *
     * @param fields 当前发布的可编辑默认值
     * @param release 只追加归属该 Helm 发布的卷
     */
    public static void addFields(Map<String, Object> fields, String release) {
        for (MonitoringStorage v : VOLUMES) {
            if (!v.release.equals(release)) {
                continue;
            }
            fields.put(v.storageClassKey(), "");
            fields.put(v.sizeKey(), v.size);
            fields.put(v.nodeKey(), "");
        }
    }

    static MonitoringStorage forField(String key) {
        return VOLUMES.stream().filter(v -> key.equals(v.nodeKey()) || key.equals(v.sizeKey())
                || key.equals(v.storageClassKey())).findFirst().orElse(null);
    }

    String label(String key) {
        return name + (key.equals(nodeKey()) ? " 部署节点" : key.equals(sizeKey()) ? " 存储容量" : " 存储类");
    }

    /** 识别配置中与节点选择有关的键。 */
    public static boolean isNode(String key) {
        return key.endsWith(".nodeSelector") && forField(key) != null;
    }

    /**
     * 将监控存储的节点选择转换为标签映射，避免把主机名标签中的点当作 Helm 配置路径分隔符。
     *
     * @param key 监控存储配置路径
     * @param value 表单字段值，节点选择字段传入主机名标签值
     * @return 节点选择字段对应的标签映射，其他字段原样返回
     */
    public static Object chartValue(String key, Object value) {
        return isNode(key) ? Map.of(HOSTNAME, value) : value;
    }

    /**
     * 回填监控存储表单时，从节点选择器中取出主机名标签值。
     *
     * @param key 监控存储配置路径
     * @param value 从 Chart 配置中读取的值
     * @return 节点选择映射中的主机名，缺少该标签时为 {@code null}。其他输入原样返回
     */
    public static Object displayValue(String key, Object value) {
        return isNode(key) && value instanceof Map<?, ?> m ? m.get(HOSTNAME) : value;
    }

    private static Object saved(Map<String, Object> values, String key) {
        Object current = values;
        for (String part : key.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(part);
        }
        return displayValue(key, current);
    }

    /** 仅操作本次反序列化的失败快照。清空节点不能误删 Chart 其他 selector。 */
    public static void clearRetrySelections(Map<String, Map<String, Object>> retry, Map<String, Object> edits) {
        if (edits == null) {
            return;
        }
        for (MonitoringStorage v : VOLUMES) {
            // 只有显式清空才撤销上次保存的选择，未提交的字段继续沿用。
            clearSelection(retry, v.release, v.nodeKey(), edits);
            clearSelection(retry, v.release, v.storageClassKey(), edits);
        }
    }

    /** 清空固定节点时仅移除 hostname，保留选择器中其余约束。 */
    private static void clearSelection(Map<String, Map<String, Object>> retry, String release, String key,
                                       Map<String, Object> edits) {
        if (!"".equals(edits.get(key))) {
            return;
        }
        Object cursor = retry.get(release);
        String[] parts = key.split("\\.");
        for (int i = 0; i < parts.length - 1 && cursor instanceof Map<?, ?> map; i++) {
            cursor = map.get(parts[i]);
        }
        if (!(cursor instanceof Map<?, ?> parent)) {
            return;
        }
        String field = parts[parts.length - 1];
        if (isNode(key) && parent.get(field) instanceof Map<?, ?> selector) {
            selector.remove(HOSTNAME);
            if (!selector.isEmpty()) {
                return;
            }
        }
        parent.remove(field);
    }

    /**
     * 核对监控存储的配置和可用条件。
     *
     * @param releases 本次待校验的 Helm 发布定义
     * @param edits 本次提交的存储配置，按表单字段名索引
     * @param previous 按发布名称索引的上次配置，用来核对已有存储选项
     * @param clusterId 目标集群标识
     * @param k8s 按需查询目标集群节点和存储类的客户端
     */
    public static void check(List<ReleaseSpec> releases, Map<String, Object> edits,
                             Map<String, Map<String, Object>> previous, String clusterId, K8sClient k8s) {
        if (edits == null || edits.isEmpty()) {
            return;
        }
        // 同一批校验共用按需读取的节点和存储类，后续请求重新查询。
        StorageChecks checks = new StorageChecks(clusterId, k8s);
        for (ReleaseSpec spec : releases) {
            for (String key : spec.editableValues().keySet()) {
                checks.validate(spec, key, edits, previous);
            }
        }
    }

    /** 仅在一次表单校验中复用查询结果，按原字段顺序检查，遇到错误立即终止。 */
    private static final class StorageChecks {
        private final String clusterId;
        private final K8sClient k8s;
        private List<NodeDTO> nodes;
        private List<StorageClassDTO> classes;

        private StorageChecks(String clusterId, K8sClient k8s) {
            this.clusterId = clusterId;
            this.k8s = k8s;
        }

        private void validate(ReleaseSpec spec, String key, Map<String, Object> edits,
                              Map<String, Map<String, Object>> previous) {
            MonitoringStorage v = forField(key);
            if (v == null || !edits.containsKey(key)) {
                return;
            }
            if (!(edits.get(key) instanceof String value) || !value.equals(value.trim())) {
                throw error(v.label(key) + "格式错误");
            }
            Map<String, Object> before = previous.get(spec.releaseName());
            if (before != null) {
                // 旧快照缺少该字段时，用发布规格中的可编辑值作为比较基准。值未变化时跳过后续校验。
                Object old = saved(before, key);
                if (!value.equals(old == null ? spec.editableValues().get(key) : old)) {
                    throw error(v.name + " 已有持久卷。请通过 PVC 扩容，变更存储类或固定节点需要先迁移数据");
                }
                return;
            }
            if (key.equals(v.sizeKey())) {
                if (!CAPACITY.matcher(value).matches()) {
                    throw error(v.label(key) + "请填写带单位的正数，如 10Gi");
                }
            } else if (!value.isEmpty() && key.equals(v.storageClassKey())) {
                if (classes == null) {
                    StorageClassDTO q = new StorageClassDTO();
                    q.setClusterId(clusterId);
                    classes = k8s.list(q);
                }
                if (classes == null || classes.stream().noneMatch(sc -> value.equals(sc.getName()))) {
                    throw error(v.name + " 的存储类不存在，请重新选择");
                }
            } else if (!value.isEmpty()) {
                if (nodes == null) {
                    NodeDTO q = new NodeDTO();
                    q.setClusterId(clusterId);
                    nodes = k8s.list(q);
                }
                List<NodeDTO> matches = nodes == null ? List.<NodeDTO>of() : nodes.stream()
                        .filter(n -> n.getLabels() != null && value.equals(n.getLabels().get(HOSTNAME))).toList();
                if (matches.size() != 1 || !available(matches.get(0))) {
                    throw error(v.name + " 无法唯一匹配可调度的 Linux 节点，请检查 hostname 标签、就绪状态和污点");
                }
            }
        }
    }

    private static boolean available(NodeDTO node) {
        return "True".equals(node.getStatus()) && !Boolean.TRUE.equals(node.getUnschedulable())
                && "linux".equals(node.getLabels().get("kubernetes.io/os"))
                && (node.getTaints() == null || node.getTaints().stream()
                .noneMatch(t -> "NoSchedule".equals(t.getEffect()) || "NoExecute".equals(t.getEffect())));
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
