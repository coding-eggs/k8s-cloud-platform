package com.coding.k8score.operations.monitoring;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.k8score.converter.impl.monitoring.PrometheusRuleConverter;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * PrometheusRule 操作（monitoring.coreos.com/v1 CRD，fabric8 通用 CRD API）。
 * 集群未装 Prometheus Operator 时 apiserver 返回 404，由上层异常体系透出。
 */
@Slf4j
@RequiredArgsConstructor
public class PrometheusRuleOperations implements NamespacedOperations<PrometheusRuleDTO> {

    public final static String apiVersion = "monitoring.coreos.com/v1";

    private static final CustomResourceDefinitionContext CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup("monitoring.coreos.com")
            .withVersion("v1")
            .withKind("PrometheusRule")
            .withPlural("prometheusrules")
            .withScope("Namespaced")
            .build();

    private final KubernetesClient client;

    private final PrometheusRuleConverter converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 按查询条件列出 PrometheusRule 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<PrometheusRuleDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<GenericKubernetesResource> items = client.genericKubernetesResources(CRD)
                .inNamespace(ns).list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 跨全部命名空间列举（平台侧；本实例必须是 admin client，见 {@link NamespacedOperations#listAll}）。
     * <p>返回的每个 item 自带其所在 namespace —— converter 从 metadata 取，本方法<b>不做</b>统一回填。
     */
    @Override
    public List<PrometheusRuleDTO> listAll(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<GenericKubernetesResource> items = client.genericKubernetesResources(CRD)
                .inAnyNamespace().list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 按名称读取 PrometheusRule 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public PrometheusRuleDTO get(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        GenericKubernetesResource res = client.genericKubernetesResources(CRD)
                .inNamespace(namespace)
                .withName(name)
                .get();
        return converter.revert(res);
    }

    /**
     * 创建 PrometheusRule 资源，通过 Server-Side Apply 提交变更。
     *
     * @return 创建操作的返回结果
     */
    @Override
    public PrometheusRuleDTO create(PrometheusRuleDTO rule) {
        String namespace = rule.getNamespace();
        String name = rule.getName();
        if (checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        GenericKubernetesResource in = converter.convert(rule);

        GenericKubernetesResource created = client.genericKubernetesResources(CRD)
                .inNamespace(namespace)
                .resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(created);
    }

    /**
     * 更新 PrometheusRule 资源，通过 Server-Side Apply 提交变更。
     *
     * @return 更新操作的返回结果
     */
    @Override
    public PrometheusRuleDTO update(PrometheusRuleDTO rule) {
        String namespace = rule.getNamespace();
        String name = rule.getName();
        // fetch-overlay：先取线上对象，converter 按组名/规则名对齐覆盖建模字段，
        // 保留 spec.groups 与 group.rules 里未建模的外部字段（两个列表都是 atomic）
        GenericKubernetesResource live = client.genericKubernetesResources(CRD)
                .inNamespace(namespace)
                .withName(name)
                .get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        GenericKubernetesResource in = converter.convertForUpdate(rule, live);
        GenericKubernetesResource updated = client.genericKubernetesResources(CRD)
                .inNamespace(namespace)
                .resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(updated);
    }

    /**
     * 检查 PrometheusRule 资源是否存在。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源存在时为 true
     */
    public boolean checkExist(String namespace, String name) {
        GenericKubernetesResource existing = client.genericKubernetesResources(CRD)
                .inNamespace(namespace)
                .withName(name)
                .get();
        return existing != null;
    }

    /**
     * 删除指定的 PrometheusRule 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.genericKubernetesResources(CRD).inNamespace(namespace)
                .withName(name)
                .delete();
    }

    /**
     * 导出 YAML 格式的 PrometheusRule 资源，序列化前移除 managedFields。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        GenericKubernetesResource res = client.genericKubernetesResources(CRD)
                .inNamespace(namespace)
                .withName(name)
                .get();
        if (res != null && res.getMetadata() != null) {
            res.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(res);
    }

}
