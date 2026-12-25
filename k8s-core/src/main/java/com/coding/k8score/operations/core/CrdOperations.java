package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.CrdDTO;
import com.coding.common.models.k8s.dto.ExtensionSourceDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.GenericKubernetesResourceList;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ListMeta;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceConversion;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionCondition;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionList;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionSpec;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionStatus;
import io.fabric8.kubernetes.api.model.apiextensions.v1.CustomResourceDefinitionVersion;
import io.fabric8.kubernetes.api.model.apiextensions.v1.ServiceReference;
import io.fabric8.kubernetes.api.model.apiextensions.v1.WebhookClientConfig;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.MixedOperation;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.RequiredArgsConstructor;

import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 只接受 CRD 名称。API 组、版本、资源路径和作用域均来自本集群的实时定义。 */
@RequiredArgsConstructor
public class CrdOperations {
    private static final Pattern NAME = Pattern.compile("[a-z0-9](?:[a-z0-9.-]*[a-z0-9])?");
    private static final int PAGE_SIZE = 50;
    private final KubernetesClient client;

    /**
     * 按查询条件列出 Crd 资源。
     *
     * @return 符合条件的资源列表
     */
    public List<CrdDTO> list() {
        // schema 可能很大，每批仅保留清单投影，避免一次持有全量定义。
        NonNamespaceOperation<CustomResourceDefinition,
                CustomResourceDefinitionList, Resource<CustomResourceDefinition>> api =
                client.apiextensions().v1().customResourceDefinitions();
        List<CrdDTO> result = new ArrayList<>();
        String token = null;
        do {
            CustomResourceDefinitionList page = api.list(PAGE_SIZE, token);
            result.addAll(describePage(page.getItems()));
            token = page.getMetadata() == null ? null : page.getMetadata().getContinue();
        } while (token != null && !token.isBlank());
        return result;
    }

    private List<CrdDTO> describePage(List<CustomResourceDefinition> definitions) {
        Map<String, Set<String>> targets = new HashMap<>();
        for (CustomResourceDefinition crd : definitions) {
            WebhookClientConfig config = conversion(crd);
            if (config == null || config.getService() == null) {
                continue;
            }
            ServiceReference ref = config.getService();
            targets.computeIfAbsent(ref.getNamespace(), ignored -> new HashSet<>()).add(ref.getName());
        }
        WebhookBackends backends = new WebhookBackends(client, targets);
        return definitions.stream().map(crd -> describe(crd, backends)).toList();
    }

    private static WebhookClientConfig conversion(CustomResourceDefinition crd) {
        CustomResourceConversion conversion = crd.getSpec().getConversion();
        return conversion != null && "Webhook".equals(conversion.getStrategy()) && conversion.getWebhook() != null
                ? conversion.getWebhook().getClientConfig() : null;
    }

    /** 整理自定义资源定义的版本和作用域等信息。 */
    static CrdDTO describe(CustomResourceDefinition crd, WebhookBackends backends) {
        ObjectMeta m = crd.getMetadata();
        CustomResourceDefinitionSpec spec = crd.getSpec();
        CustomResourceDefinitionStatus status = crd.getStatus();
        WebhookClientConfig config = conversion(crd);
        WebhookBackends.Target target = null;
        if (config != null) {
            ServiceReference ref = config.getService();
            target = ref == null ? WebhookBackends.url(config.getUrl())
                    : backends.service(ref.getNamespace(), ref.getName(), ref.getPort());
        }
        String state = "PENDING";
        String reason = null;
        if (status != null) {
            for (CustomResourceDefinitionCondition c : status.getConditions()) {
                if ("NamesAccepted".equals(c.getType()) && "False".equals(c.getStatus())) {
                    state = "CONFLICT";
                    reason = c.getReason();
                    break;
                }
                if ("Established".equals(c.getType())) {
                    state = "True".equals(c.getStatus()) ? "ESTABLISHED" : "PENDING";
                    reason = c.getReason();
                }
            }
        }
        if (m.getDeletionTimestamp() != null) {
            state = "TERMINATING";
        }
        List<String> served = spec.getVersions().stream().filter(v -> Boolean.TRUE.equals(v.getServed()))
                .map(CustomResourceDefinitionVersion::getName).toList();
        String storage = spec.getVersions().stream().filter(v -> Boolean.TRUE.equals(v.getStorage()))
                .map(CustomResourceDefinitionVersion::getName).findFirst().orElse(null);
        ExtensionSourceDTO source = WebhookBackends.source(m);
        return new CrdDTO(m.getName(), spec.getGroup(), spec.getNames().getKind(), spec.getScope(), served,
                storage, status == null ? List.of() : status.getStoredVersions(), state, reason, m.getCreationTimestamp(),
                source.releaseName(), source.releaseNamespace(), source.managedBy(), source.component(), owner(m),
                source.controller(), source.controllerGroup(), target == null ? null : target.address(),
                target == null ? null : target.status(), target == null ? null : target.serviceSource());
    }

    private static String owner(ObjectMeta m) {
        return m.getOwnerReferences().stream().map(o -> o.getKind() + "/" + o.getName()).collect(Collectors.joining(", "));
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }

    static String checked(String name) {
        if (name == null || name.length() > 253 || !NAME.matcher(name).matches() || name.contains("..")) {
            throw error("自定义资源名称或命名空间无效");
        }
        return name;
    }

    private CustomResourceDefinition definition(String name) {
        CustomResourceDefinition crd =
                client.apiextensions().v1().customResourceDefinitions().withName(checked(name)).get();
        if (crd == null) {
            throw error("CRD 已不存在，请刷新列表");
        }
        return crd;
    }

    static CustomResourceDefinitionContext context(CustomResourceDefinition crd, String namespace, boolean single) {
        CustomResourceDefinitionSpec s = crd.getSpec();
        boolean namespaced = "Namespaced".equals(s.getScope());
        if (namespace != null) {
            if (!namespaced || checked(namespace).length() > 63 || namespace.contains(".")) {
                throw error("命名空间与 CRD 作用域不符");
            }
        } else if (single && namespaced) {
            throw error("查看该实例必须指定命名空间");
        }
        CustomResourceDefinitionVersion version = s.getVersions().stream().filter(v -> Boolean.TRUE.equals(v.getServed()))
                .max(Comparator.comparing(v -> Boolean.TRUE.equals(v.getStorage())))
                .orElseThrow(() -> error("该 CRD 没有可访问的版本"));
        return new CustomResourceDefinitionContext.Builder().withGroup(s.getGroup()).withVersion(version.getName())
                .withKind(s.getNames().getKind()).withPlural(s.getNames().getPlural()).withScope(s.getScope()).build();
    }

    /** 列出指定自定义资源定义的实例。 */
    public CrdDTO.Page instances(CrdDTO.Query q) {
        CustomResourceDefinition crd = definition(q.crdName());
        MixedOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> operation =
                client.genericKubernetesResources(context(crd, q.namespace(), false));
        try {
            GenericKubernetesResourceList page = q.namespace() == null
                    ? operation.inAnyNamespace().list(PAGE_SIZE, q.continueToken())
                    : operation.inNamespace(q.namespace()).list(PAGE_SIZE, q.continueToken());
            List<CrdDTO.Instance> rows = page.getItems().stream().map(HasMetadata::getMetadata)
                    .map(m -> new CrdDTO.Instance(m.getName(), m.getNamespace(), m.getCreationTimestamp(), owner(m))).toList();
            ListMeta meta = page.getMetadata();
            return new CrdDTO.Page(rows, meta == null ? null : meta.getContinue(),
                    meta == null ? null : meta.getRemainingItemCount());
        } catch (KubernetesClientException e) {
            if (e.getCode() == 410) {
                throw error("实例列表已过期，请重新加载");
            }
            throw error("读取实例失败，请检查权限与转换 Webhook（状态码 " + e.getCode() + "）");
        }
    }

    /**
     * 导出 YAML 格式的 Crd 资源。
     *
     * @return 资源清单文本
     */
    public String yaml(CrdDTO.Query q) {
        CustomResourceDefinition crd = definition(q.crdName());
        if (q.name() == null) {
            return CrdYaml.render(crd);
        }
        String name = checked(q.name());
        MixedOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> op =
                client.genericKubernetesResources(context(crd, q.namespace(), true));
        try {
            GenericKubernetesResource item =
                    q.namespace() == null ? op.withName(name).get() : op.inNamespace(q.namespace()).withName(name).get();
            if (item == null) {
                throw error("实例已不存在，请刷新列表");
            }
            return CrdYaml.render(item);
        } catch (KubernetesClientException e) {
            throw error("读取实例 YAML 失败，请检查权限与转换 Webhook（状态码 " + e.getCode() + "）");
        }
    }
}
