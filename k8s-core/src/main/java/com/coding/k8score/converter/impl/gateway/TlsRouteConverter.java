package com.coding.k8score.converter.impl.gateway;

import com.coding.k8score.converter.MetaUtil;

import com.coding.common.models.k8s.dto.TlsRouteDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TlsRouteDTO ⇄ GenericKubernetesResource（gateway.networking.k8s.io，命名空间级）。
 * <p>比 TCP/UDPRoute 多一个 {@code spec.hostnames}（SNI 名）。<b>SNI 不在 rules 里</b> ——
 * 所有 Gateway API v1.x 版本（含 v1alpha2）都用 {@code spec.hostnames}，旧实验 API 的
 * {@code rules[].matches[].sniHostname} 已不存在（见 {@code TlsRouteDTO} 的类注释）。
 * <p>CRD 版本语义见 {@link TcpRouteConverter} 的类注释。
 */
public class TlsRouteConverter {

    public static final String GROUP = "gateway.networking.k8s.io";
    public static final String KIND = "TLSRoute";

    private static final List<String> MODELED_SPEC_KEYS = List.of("parentRefs", "hostnames", "rules");

    private final String crdVersion;

    public TlsRouteConverter(String crdVersion) {
        this.crdVersion = crdVersion;
    }

    /** 返回当前路由使用的 CRD 版本。 */
    public String crdVersion() {
        return crdVersion;
    }

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    public String apiVersion() {
        return GROUP + "/" + crdVersion;
    }

    /**
     * 将 TlsRouteDTO 转换为 集群资源对象。
     *
     * @param dto 待转换的资源描述
     * @return 转换后的 GenericKubernetesResource
     */
    public GenericKubernetesResource convert(TlsRouteDTO dto) {
        GenericKubernetesResource res = new GenericKubernetesResource();
        res.setApiVersion(apiVersion());
        res.setKind(KIND);
        res.setMetadata(new ObjectMetaBuilder()
                .withName(dto.getName())
                .withNamespace(dto.getNamespace())
                .withLabels(dto.getLabels())
                .build());

        Map<String, Object> spec = new LinkedHashMap<>();
        // 父引用指定挂载位置，域名列表独立保存，规则按四层后端引用转换。
        GatewaySpecUtil.putNonEmpty(spec, "parentRefs", GatewaySpecUtil.toParentRefMaps(dto.getParentRefs()));
        GatewaySpecUtil.putNonEmpty(spec, "hostnames", dto.getHostnames());
        GatewaySpecUtil.putNonEmpty(spec, "rules", GatewaySpecUtil.toL4RuleMaps(dto.getRules()));

        res.setAdditionalProperty("spec", spec);
        return res;
    }

    /**
     * 将 GenericKubernetesResource 转换为 平台资源视图。
     *
     * @param res 集群返回的资源对象
     * @return 转换后的 TlsRouteDTO
     */
    public TlsRouteDTO revert(GenericKubernetesResource res) {
        TlsRouteDTO dto = new TlsRouteDTO();
        if (res == null) {
            return dto;
        }
        if (res.getMetadata() != null) {
            dto.setName(res.getMetadata().getName());
            dto.setNamespace(res.getMetadata().getNamespace());
            dto.setLabels(res.getMetadata().getLabels());
            dto.setAnnotations(MetaUtil.annotations(res.getMetadata()));
            dto.setOwnerReferences(MetaUtil.ownerRefs(res.getMetadata()));
            if (res.getMetadata().getCreationTimestamp() != null) {
                dto.setCreationTime(res.getMetadata().getCreationTimestamp());
            }
        }
        Map<String, Object> spec = GatewaySpecUtil.specOf(res);
        if (spec != null) {
            dto.setParentRefs(GatewaySpecUtil.parentRefs(spec));
            dto.setHostnames(GatewaySpecUtil.asStringList(spec.get("hostnames")));
            dto.setRules(GatewaySpecUtil.l4Rules(spec));
        }
        // 各父资源的接受情况来自状态区，未回报时保留空值。
        dto.setParentStatuses(GatewaySpecUtil.parentStatuses(GatewaySpecUtil.statusOf(res)));
        return dto;
    }

    /** 构造用于更新已有路由的资源对象。 */
    public GenericKubernetesResource convertForUpdate(TlsRouteDTO dto, GenericKubernetesResource live) {
        GenericKubernetesResource res = convert(dto);
        Map<String, Object> dtoSpec = GatewaySpecUtil.mapOf(res.getAdditionalProperties().get("spec"));
        if (dtoSpec == null) {
            dtoSpec = new LinkedHashMap<>();
        }
        Map<String, Object> outSpec = new LinkedHashMap<>();
        Map<String, Object> liveSpec = GatewaySpecUtil.specOf(live);
        if (liveSpec != null) {
            outSpec.putAll(liveSpec);
        }
        // 父引用、域名和规则按字段整体替换，表单清空时移除旧字段。
        for (String key : MODELED_SPEC_KEYS) {
            if (dtoSpec.containsKey(key)) {
                outSpec.put(key, dtoSpec.get(key));
            } else {
                outSpec.remove(key);
            }
        }
        res.setAdditionalProperty("spec", outSpec);
        return res;
    }

}
