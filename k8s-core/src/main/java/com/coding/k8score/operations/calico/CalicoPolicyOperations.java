package com.coding.k8score.operations.calico;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.CalicoPolicyKind;
import com.coding.common.models.k8s.dto.CalicoPolicyResourceDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.springframework.util.StringUtils;

import java.net.URI;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.coding.common.models.k8s.CalicoPolicyKind.GLOBAL_NETWORK_POLICY;
import static com.coding.common.models.k8s.CalicoPolicyKind.checkedName;

/** 只处理集群级 GlobalNetworkPolicy 和 HostEndpoint。手动资源使用 create、带版本的 update/delete。 */
public final class CalicoPolicyOperations {
    private static final String TIER_LABEL = "projectcalico.org/tier";
    private static final String MANAGED_LABEL = "platform.coding/managed-by";
    private static final String AUTO_LABEL = "projectcalico.org/created-by";
    private static final Set<String> SYSTEM_TIERS = Set.of("kube-admin", "kube-baseline", "calico-system",
            "adminnetworkpolicy", "baselineadminnetworkpolicy");
    private static final Set<String> ACTIONS = Set.of("Allow", "Deny", "Log", "Pass");
    private final KubernetesClient client;
    private final String clusterId;
    private final CalicoPolicyApi api;
    private final CustomResourceDefinitionContext context;
    private final boolean policy;

    /**
     * 按目标集群支持的 Calico API 版本选择资源入口。全局网络策略与主机端点使用不同的资源定义。
     *
     * @param client 目标集群客户端
     * @param clusterId 回填到查询结果的集群标识
     * @param type 要操作的 Calico 资源类型
     */
    public CalicoPolicyOperations(KubernetesClient client, String clusterId, CalicoPolicyKind type) {
        this.client = client;
        this.clusterId = clusterId;
        api = CalicoPolicyApi.resolve(client);
        policy = type == GLOBAL_NETWORK_POLICY;
        context = policy ? api.globalNetworkPolicies() : api.hostEndpoints();
    }

    /**
     * 按查询条件列出 CalicoPolicy 资源。
     *
     * @param labelSelector 标签选择条件
     * @return 符合条件的资源列表
     */
    public List<CalicoPolicyResourceDTO> list(String labelSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        return client.genericKubernetesResources(context).list(options).getItems().stream().map(this::view).toList();
    }

    /**
     * 按名称读取 CalicoPolicy 资源。
     *
     * @param name 目标名称
     * @return 查得的资源信息
     */
    public CalicoPolicyResourceDTO get(String name) { return view(required(name)); }

    /**
     * 导出 YAML 格式的 CalicoPolicy 资源，序列化前移除 managedFields。
     *
     * @param name 目标名称
     * @return 资源清单文本
     */
    public String yaml(String name) {
        GenericKubernetesResource current = required(name);
        current.getMetadata().setManagedFields(null);
        return Serialization.asYaml(current);
    }

    /**
     * 创建 CalicoPolicy 资源。
     *
     * @return 创建操作的返回结果
     */
    public CalicoPolicyResourceDTO create(CalicoPolicyResourceDTO body) {
        String name = checkedName(body.getName());
        Map<String, Object> spec = checkedSpec(body);
        if (policy) {
            // 按当前 Calico API 与策略层生成实际资源名，生成后的名称也须通过校验。
            name = checkedName(api.policyName(name, tier(spec)));
        }
        GenericKubernetesResource resource = new GenericKubernetesResource();
        resource.setApiVersion(api.apiVersion());
        resource.setKind(context.getKind());
        resource.setMetadata(new ObjectMetaBuilder().withName(name).build());
        populate(resource, body, spec);
        return view(client.genericKubernetesResources(context).resource(resource).create());
    }

    /**
     * 核对可编辑性和资源版本后更新 Calico 全局网络策略或主机端点。
     *
     * @param name 要更新的资源名称
     * @param body 待提交的资源配置及读取该资源时取得的版本号
     * @return 由集群更新结果转换的资源详情
     */
    public CalicoPolicyResourceDTO update(String name, CalicoPolicyResourceDTO body) {
        // 先读线上对象并校验可编辑性和资源版本，后续变更沿用这份对象。
        GenericKubernetesResource current = editable(name, body.getResourceVersion());
        Map<String, Object> spec = checkedSpec(body);
        // 按新旧配置解析出的策略层比较，避免通过更新将策略移到其他层。
        if (policy && !tier(spec).equals(tier(specOf(current)))) {
            throw invalid("修改策略时不能更换 tier");
        }
        populate(current, body, spec);
        return view(client.genericKubernetesResources(context).resource(current).lockResourceVersion().update());
    }

    /**
     * 删除指定的 CalicoPolicy 资源。
     *
     * @param name 目标名称
     * @param resourceVersion 资源版本
     */
    public void delete(String name, String resourceVersion) {
        GenericKubernetesResource current = editable(name, resourceVersion);
        client.genericKubernetesResources(context).resource(current).lockResourceVersion().delete();
    }

    private GenericKubernetesResource required(String name) {
        GenericKubernetesResource live = client.genericKubernetesResources(context).withName(checkedName(name)).get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        return live;
    }

    private GenericKubernetesResource editable(String name, String version) {
        GenericKubernetesResource current = required(name);
        assertEditable(current);
        if (!StringUtils.hasText(version) || !version.equals(current.getMetadata().getResourceVersion())) {
            throw invalid("资源版本已变化，请刷新后重试");
        }
        return current;
    }

    private void populate(GenericKubernetesResource resource, CalicoPolicyResourceDTO body, Map<String, Object> spec) {
        ObjectMeta meta = resource.getMetadata();
        if (body.getLabels() != null) {
            meta.setLabels(new LinkedHashMap<>(body.getLabels()));
        }
        if (body.getAnnotations() != null) {
            meta.setAnnotations(new LinkedHashMap<>(body.getAnnotations()));
        }
        if (policy) {
            LinkedHashMap<String, String> labels =
                    meta.getLabels() == null ? new LinkedHashMap<String, String>() : new LinkedHashMap<>(meta.getLabels());
            labels.put(TIER_LABEL, tier(spec));
            meta.setLabels(labels);
        }
        resource.setAdditionalProperty("spec", spec);
        // 不能靠提交新名称、标签或注解抢占自动管理资源。
        assertEditable(resource);
    }

    private void assertEditable(GenericKubernetesResource resource) {
        String reason = readOnlyReason(resource);
        if (reason != null) {
            throw invalid(reason);
        }
    }

    private String readOnlyReason(GenericKubernetesResource resource) {
        ObjectMeta meta = resource.getMetadata();
        String name = meta.getName();
        Map<String, String> labels = meta.getLabels() == null ? Map.<String, String>of() : meta.getLabels();
        Map<String, String> annotations =
                meta.getAnnotations() == null ? Map.<String, String>of() : meta.getAnnotations();
        if (labels.containsKey(AUTO_LABEL)) {
            return "Calico 自动管理的资源仅供查看";
        }
        // 管理标签、Helm 发布标记和控制器引用任一表明外部管理时，仅允许查看。
        if (labels.containsKey(MANAGED_LABEL) || annotations.containsKey(MANAGED_LABEL)
                || annotations.containsKey("meta.helm.sh/release-name")
                || (meta.getOwnerReferences() != null && !meta.getOwnerReferences().isEmpty())) {
            return "平台、Helm 或其他控制器管理的资源仅供查看";
        }
        // 系统策略层和保留名称前缀分别判定，命中任一条件就只允许查看。
        if (policy && (SYSTEM_TIERS.contains(tier(specOf(resource))) || name.startsWith("kanp.")
                || name.startsWith("kbanp.") || name.startsWith("knp."))) {
            return "系统策略仅供查看";
        }
        if (meta.getDeletionTimestamp() != null) {
            return "资源正在删除";
        }
        return null;
    }

    private CalicoPolicyResourceDTO view(GenericKubernetesResource resource) {
        ObjectMeta meta = resource.getMetadata();
        CalicoPolicyResourceDTO dto = new CalicoPolicyResourceDTO();
        dto.setClusterId(clusterId);
        dto.setKind(context.getKind());
        dto.setApiVersion(api.apiVersion());
        dto.setName(meta.getName());
        dto.setLabels(meta.getLabels());
        dto.setAnnotations(meta.getAnnotations());
        dto.setResourceVersion(meta.getResourceVersion());
        dto.setCreationTime(meta.getCreationTimestamp());
        dto.setSpec(specOf(resource));
        dto.setReadOnlyReason(readOnlyReason(resource));
        dto.setManaged(dto.getReadOnlyReason() != null);
        return dto;
    }

    private static Map<String, Object> specOf(GenericKubernetesResource resource) {
        Map<String, Object> spec = resource.get("spec");
        return spec == null ? Map.of() : spec;
    }

    private static String tier(Map<String, Object> spec) {
        return spec.get("tier") instanceof String s && !s.isBlank() ? s : "default";
    }

    private Map<String, Object> checkedSpec(CalicoPolicyResourceDTO body) {
        if (body.getSpec() == null || body.getSpec().isEmpty()) {
            throw invalid("请填写 spec");
        }
        LinkedHashMap<String, Object> spec = new LinkedHashMap<>(body.getSpec());
        if (policy) {
            validatePolicy(spec);
        }
        else {
            validateEndpoint(spec);
        }
        return spec;
    }

    /** 在提交前核对策略作用域及规则字段。 */
    private static void validatePolicy(Map<String, Object> spec) {
        if (!hasText(spec, "selector") && !hasText(spec, "namespaceSelector") && !hasText(spec, "serviceAccountSelector")) {
            throw invalid("请显式填写策略选择器，匹配所有端点请使用 all()");
        }
        if (spec.containsKey("tier") && !(spec.get("tier") instanceof String)) {
            throw invalid("tier 必须为字符串");
        }
        String tier = checkedName(tier(spec));
        if (tier.contains(".")) {
            throw invalid("tier 名称不能包含点");
        }
        spec.put("tier", tier);
        for (String flag : List.of("preDNAT", "doNotTrack", "applyOnForward")) {
            if (spec.containsKey(flag) && !(spec.get(flag) instanceof Boolean)) {
                throw invalid(flag + " 必须为布尔值");
            }
        }
        boolean preDnat = Boolean.TRUE.equals(spec.get("preDNAT"));
        boolean untracked = Boolean.TRUE.equals(spec.get("doNotTrack"));
        if (preDnat && untracked) {
            throw invalid("preDNAT 和 doNotTrack 不能同时开启");
        }
        if ((preDnat || untracked) && !Boolean.TRUE.equals(spec.get("applyOnForward"))) {
            throw invalid("启用 preDNAT 或 doNotTrack 时需同时开启 applyOnForward");
        }
        List<?> ingress = list(spec, "ingress");
        List<?> egress = list(spec, "egress");
        if (!spec.containsKey("types")) {
            // 旧版存储 CRD 没有 v3 的准入默认值。
            spec.put("types", egress.isEmpty() ? List.of("Ingress")
                    : ingress.isEmpty() ? List.of("Egress") : List.of("Ingress", "Egress"));
        }
        List<?> types = list(spec, "types");
        if (types.isEmpty() || types.stream().anyMatch(t -> !"Ingress".equals(t) && !"Egress".equals(t))) {
            throw invalid("策略方向必须为 Ingress 或 Egress");
        }
        if (preDnat && (!egress.isEmpty() || types.contains("Egress"))) {
            throw invalid("preDNAT 只能用于入站策略");
        }
        if ((!ingress.isEmpty() && !types.contains("Ingress")) || (!egress.isEmpty() && !types.contains("Egress"))) {
            throw invalid("策略规则与 types 指定的方向不一致");
        }
        for (List<? extends Object> rules : List.of(ingress, egress)) {
            for (Object rule : rules) {
                if (!(rule instanceof Map<?, ?> map) || !(map.get("action") instanceof String action)
                        || !ACTIONS.contains(action)) {
                    throw invalid("策略规则必须指定 Allow、Deny、Log 或 Pass");
                }
            }
        }
    }

    private static void validateEndpoint(Map<String, Object> spec) {
        if (!hasText(spec, "node")) {
            throw invalid("请填写主机端点所在节点");
        }
        List<?> ips = list(spec, "expectedIPs");
        if (!hasText(spec, "interfaceName") && ips.isEmpty()) {
            throw invalid("接口名称和预期 IP 至少需要一项");
        }
        for (Object ip : ips) {
            if (!(ip instanceof String s) || !literalAddress(s)) {
                throw invalid("请填写有效的 IPv4 或 IPv6 地址");
            }
        }
    }

    /** 仅检查字面 IP，避免将表单提供的字符串发到 DNS。 */
    private static boolean literalAddress(String s) {
        if (s.contains(":") && s.matches("[a-fA-F0-9:.]+")) {
            try {
                return URI.create("http://[" + s + "]").getHost() != null;
            } catch (IllegalArgumentException e) {
                return false;
            }
        }
        String[] octets = s.split("\\.", -1);
        if (octets.length != 4) {
            return false;
        }
        for (String part : octets) {
            if (!part.matches("0|[1-9][0-9]{0,2}") || Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private static List<?> list(Map<String, Object> spec, String key) {
        if (!spec.containsKey(key)) {
            return List.of();
        }
        if (spec.get(key) instanceof List<?> values) {
            return values;
        }
        throw invalid(key + " 必须为列表");
    }

    private static boolean hasText(Map<String, Object> spec, String key) {
        return spec.get(key) instanceof String text && !text.isBlank();
    }

    private static CloudPlatformException invalid(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
