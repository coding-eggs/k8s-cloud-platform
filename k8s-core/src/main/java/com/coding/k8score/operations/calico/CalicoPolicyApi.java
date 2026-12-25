package com.coding.k8score.operations.calico;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import java.util.List;

/** 优先使用 Calico 公共 API。仅在 v3 未提供时选择旧版 KDD CRD，读写始终使用同一版本。 */
public enum CalicoPolicyApi {
    V3("projectcalico.org", "v3"),
    LEGACY("crd.projectcalico.org", "v1");

    private final String apiVersion;
    private final CustomResourceDefinitionContext policies;
    private final CustomResourceDefinitionContext endpoints;

    CalicoPolicyApi(String group, String version) {
        apiVersion = group + "/" + version;
        policies = context(group, version, "GlobalNetworkPolicy", "globalnetworkpolicies");
        endpoints = context(group, version, "HostEndpoint", "hostendpoints");
    }

    private static CustomResourceDefinitionContext context(String group, String version, String kind, String plural) {
        return new CustomResourceDefinitionContext.Builder()
                .withGroup(group).withVersion(version).withKind(kind).withPlural(plural).withScope("Cluster").build();
    }

    public static CalicoPolicyApi resolve(KubernetesClient client) {
        for (CalicoPolicyApi api : values()) {
            try {
                APIResourceList discovery = client.getApiResources(api.apiVersion);
                if (discovery == null || discovery.getResources() == null) {
                    continue;
                }
                List<String> resources = discovery.getResources().stream().filter(r -> !Boolean.TRUE.equals(r.getNamespaced()))
                        .map(r -> r.getName()).toList();
                if (resources.contains(api.policies.getPlural()) && resources.contains(api.endpoints.getPlural())) {
                    return api;
                }
            } catch (KubernetesClientException e) {
                // 禁止在权限拒绝、代理故障等情况下改走底层存储。
                if (e.getCode() != 404) {
                    throw e;
                }
            }
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "当前集群未提供 Calico 全局网络策略和主机端点 API");
    }

    public String apiVersion() { return apiVersion; }
    public boolean legacy() { return this == LEGACY; }
    public CustomResourceDefinitionContext globalNetworkPolicies() { return policies; }
    public CustomResourceDefinitionContext hostEndpoints() { return endpoints; }

    /** v3.30 libcalico-go 的 BackendTieredPolicyName 在 KDD 存储层要求 default. 前缀。 */
    public String policyName(String name, String tier) {
        String effectiveTier = tier == null || tier.isBlank() ? "default" : tier;
        if (name.startsWith(effectiveTier + ".")) {
            return name;
        }
        return legacy() || !"default".equals(effectiveTier) ? effectiveTier + "." + name : name;
    }
}
