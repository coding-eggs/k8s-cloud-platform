package com.coding.k8sserver.components;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.KubernetesClientTimeoutException;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import io.fabric8.kubernetes.client.utils.Serialization;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

/** HostEndpoint 由 Calico 控制器创建。平台只管理默认配置中的自动创建开关。 */
public final class CalicoHostEndpoints {
    private static final YAMLMapper YAML = YAMLMapper.builder().build();
    private static final CustomResourceDefinitionContext INSTALLATION = new CustomResourceDefinitionContext.Builder()
            .withGroup("operator.tigera.io").withVersion("v1").withKind("Installation")
            .withPlural("installations").withScope("Cluster").build();
    private static final CustomResourceDefinitionContext CONFIG = config("projectcalico.org", "v3");
    private static final CustomResourceDefinitionContext LEGACY_CONFIG = config("crd.projectcalico.org", "v1");

    private final Resource<GenericKubernetesResource> config;
    private final Map<String, String> changes;
    private final String expectedVersion;

    private CalicoHostEndpoints(Resource<GenericKubernetesResource> config, Map<String, String> changes,
                                String expectedVersion) {
        this.config = config;
        this.changes = changes;
        this.expectedVersion = expectedVersion;
    }

    private static CustomResourceDefinitionContext config(String group, String version) {
        return new CustomResourceDefinitionContext.Builder().withGroup(group).withVersion(version)
                .withKind("KubeControllersConfiguration").withPlural("kubecontrollersconfigurations")
                .withScope("Cluster").build();
    }

    /** 只读兼容旧版数据存储。编辑仅允许平台管理的 v3 默认配置。 */
    public static CalicoHostEndpointStatusDTO status(KubernetesClient client) {
        GenericKubernetesResource current = client.genericKubernetesResources(CONFIG).withName("default").get();
        boolean legacy = current == null;
        if (legacy) {
            current = client.genericKubernetesResources(LEGACY_CONFIG).withName("default").get();
        }
        if (current == null || current.get("spec", "controllers", "node") == null) {
            return readOnly(null, "未找到 Calico 默认配置或 node 控制器未启用");
        }
        Object mode = current.get("spec", "controllers", "node", "hostEndpoint", "autoCreate");
        if (mode != null && !"Enabled".equals(mode) && !"Disabled".equals(mode)) {
            return readOnly(null, "无法识别当前 HostEndpoint 自动创建模式");
        }
        boolean enabled = "Enabled".equals(mode); // Calico 缺省为 Disabled
        if (legacy) {
            return readOnly(enabled, "旧版 Calico 配置仅供查看");
        }
        GenericKubernetesResource installation =
                client.genericKubernetesResources(INSTALLATION).withName("default").get();
        Map<String, String> annotations = installation == null ? null : installation.getMetadata().getAnnotations();
        if (annotations == null || !"platform-tigera-operator".equals(annotations.get("meta.helm.sh/release-name"))
                || !"tigera-operator".equals(annotations.get("meta.helm.sh/release-namespace"))) {
            return readOnly(enabled, "未确认由平台管理的 Calico 安装，配置仅供查看");
        }
        Object templates = current.get("spec", "controllers", "node", "hostEndpoint", "templates");
        Object createDefault = current.get("spec", "controllers", "node", "hostEndpoint", "createDefaultHostEndpoint");
        if ((templates instanceof Collection<?> list && !list.isEmpty()) || "Disabled".equals(createDefault)) {
            return readOnly(enabled, "已配置自定义模板或禁用默认 HostEndpoint，请在 Calico 中管理");
        }
        String version = current.getMetadata().getResourceVersion();
        if (version == null || version.isBlank()) {
            return readOnly(enabled, "缺少配置版本，请刷新后重试");
        }
        return new CalicoHostEndpointStatusDTO(enabled, true, null, version);
    }

    private static CalicoHostEndpointStatusDTO readOnly(Boolean enabled, String reason) {
        return new CalicoHostEndpointStatusDTO(enabled, false, reason, null);
    }

    /** 在 CRD 就绪后、Helm 安装前判断。升级时只有表单明确提交的变更才会写入。 */
    public static Optional<CalicoHostEndpoints> prepare(KubernetesClient client, Path chartDir, ComponentAction action,
                                                       ReleaseInstallSpecDTO spec) throws IOException {
        Resource<GenericKubernetesResource> config = client.genericKubernetesResources(CONFIG).withName("default");
        Boolean requested = spec.getCalicoHostEndpointAutoCreate();
        if (action == ComponentAction.UPGRADE) {
            if (requested == null) {
                return Optional.empty();
            }
            CalicoHostEndpointStatusDTO live = status(client);
            if (!live.editable()) {
                throw new CloudPlatformException(EnumResponseType.ERROR, live.reason());
            }
            if (!live.resourceVersion().equals(spec.getCalicoHostEndpointResourceVersion())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "HostEndpoint 配置已变化，请刷新后重试");
            }
            if (requested.equals(live.enabled())) {
                return Optional.empty();
            }
            return Optional.of(new CalicoHostEndpoints(config,
                    Map.of("autoCreate", requested ? "Enabled" : "Disabled"), live.resourceVersion()));
        }
        if (action != ComponentAction.INSTALL
                || client.genericKubernetesResources(INSTALLATION).withName("default").get() != null
                || config.get() != null) {
            return Optional.empty();
        }
        // 全新安装关闭时沿用 Calico 缺省行为，不创建或替换控制器配置。
        if (Boolean.FALSE.equals(requested)) {
            return Optional.empty();
        }
        Path file = chartDir.resolveSibling("host-endpoint-defaults.yaml");
        JsonNode values = YAML.readTree(Files.readString(file));
        String autoCreate = values.path("autoCreate").asString("");
        if ("Disabled".equals(autoCreate) && requested == null) {
            return Optional.empty();
        }
        String createDefault = values.path("createDefaultHostEndpoint").asString("");
        if (!("Enabled".equals(autoCreate) || "Disabled".equals(autoCreate))
                || !("Enabled".equals(createDefault) || "Disabled".equals(createDefault))) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "Calico HostEndpoint 默认配置无效，请检查 Chart 默认值");
        }
        return Optional.of(new CalicoHostEndpoints(config,
                Map.of("autoCreate", "Enabled", "createDefaultHostEndpoint", createDefault), null));
    }

    /** 向集群提交主机端点配置。 */
    public void apply() {
        try {
            String version = expectedVersion;
            if (version == null) {
                // 不能用只有 node 的精简对象抢先创建 default，缺失的控制器可能被禁用。
                GenericKubernetesResource current = config.get();
                if (current == null) {
                    current = config.waitUntilCondition(Objects::nonNull, 3, TimeUnit.MINUTES);
                }
                if (current == null || current.get("spec", "controllers", "node") == null) {
                    throw new CloudPlatformException(EnumResponseType.ERROR,
                            "KubeControllersConfiguration/default 的 node 控制器未就绪");
                }
                if (matches(current)) {
                    return;
                }
                version = current.getMetadata().getResourceVersion();
            }
            Map<String, Map<String, ? extends Object>> patch = Map.of("metadata", Map.of("resourceVersion", version),
                    "spec", Map.of("controllers", Map.of("node", Map.of("hostEndpoint", changes))));
            GenericKubernetesResource updated =
                    config.patch(PatchContext.of(PatchType.JSON_MERGE), Serialization.asJson(patch));
            if (!matches(updated)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "写入后核对 HostEndpoint 配置未通过");
            }
        } catch (KubernetesClientTimeoutException e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "Calico 已安装，但 HostEndpoint 初始化超时，请检查 calico-kube-controllers "
                            + "和 KubeControllersConfiguration/default", e);
        } catch (RuntimeException e) {
            // 409 表示读取后版本已变化，不能覆盖其他请求刚提交的配置。
            String reason = e instanceof KubernetesClientException k && k.getCode() == 409
                    ? "配置已变化，请刷新后重试" : FailureDiagnostics.businessMessage(e, "请检查 KubeControllersConfiguration/default");
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "Calico 已安装，但 HostEndpoint 配置写入失败，" + reason, e);
        }
    }

    private boolean matches(GenericKubernetesResource resource) {
        return resource != null && changes.entrySet().stream().allMatch(entry ->
                entry.getValue().equals(resource.get("spec", "controllers", "node", "hostEndpoint", entry.getKey())));
    }
}
