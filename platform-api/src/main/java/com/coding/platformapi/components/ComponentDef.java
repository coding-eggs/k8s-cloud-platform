package com.coding.platformapi.components;

import java.util.ArrayList;
import java.util.List;

/**
 * 一条组件定义。{@code features} 是**依赖关系的唯一写法** —— 功能 → 组件的反查由
 * {@link ClusterComponentCatalog#componentsOf} 算出来，不手写第二张表。
 *
 * @param code 组件编码
 * @param name 组件名称
 * @param apiGroup API group 判据（读 {@code k8s_cluster.capability} 列，不另探）；可空
 * @param probes   工作负载判据；可空
 * @param features 依赖此组件的功能
 */
public record ComponentDef(String code, String name, String apiGroup,
                           List<ComponentProbe> probes, List<String> features) {
    /** 组件可能涉及多个 API 组。组名只作关联线索，不能据此认定安装或资源托管关系。 */
    public List<String> extensionGroups() {
        ArrayList<String> groups = new ArrayList<String>();
        if (apiGroup != null) {
            groups.add(apiGroup);
        }
        switch (code) {
            case "tekton" -> groups.addAll(List.of("operator.tekton.dev", "triggers.tekton.dev",
                    "resolution.tekton.dev", "pipelinesascode.tekton.dev"));
            case "istio" -> groups.addAll(List.of("extensions.istio.io", "security.istio.io", "telemetry.istio.io"));
            case "cert-manager" -> groups.add("acme.cert-manager.io");
            case "calico" -> groups.addAll(List.of("operator.tigera.io", "projectcalico.org"));
            case "gpu-operator" -> groups.add("resource.nvidia.com");
        }
        return List.copyOf(groups);
    }
}
