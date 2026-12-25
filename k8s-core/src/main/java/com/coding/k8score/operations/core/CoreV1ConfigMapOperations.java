package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ConfigMapDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * corev1 ConfigMap 操作（模式同 AppV1DeploymentOperations）
 */
@Slf4j
@RequiredArgsConstructor
public class CoreV1ConfigMapOperations implements NamespacedOperations<ConfigMapDTO> {

    public final static String apiVersion = "v1";

    private final KubernetesClient client;

    private final CommonConverter<ConfigMap, ConfigMapDTO> converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 查询 configmap 列表，支持 namespace、labelSelector（原样透传）过滤
     */
    @Override
    public List<ConfigMapDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<ConfigMap> items = client.configMaps().inNamespace(ns).list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 跨全部命名空间列举（平台侧；本实例必须是 admin client，见 {@link NamespacedOperations#listAll}）。
     * <p>返回的每个 item 自带其所在 namespace —— converter 从 metadata 取，本方法<b>不做</b>统一回填。
     */
    @Override
    public List<ConfigMapDTO> listAll(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<ConfigMap> items = client.configMaps().inAnyNamespace().list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 查询 configmap
     */
    @Override
    public ConfigMapDTO get(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        ConfigMap configMap = client.configMaps()
                .inNamespace(namespace)
                .withName(name)
                .get();
        return converter.revert(configMap);
    }

    /**
     * 创建 ConfigMap 资源，通过 Server-Side Apply 提交变更。
     *
     * @return 创建操作的返回结果
     */
    @Override
    public ConfigMapDTO create(ConfigMapDTO configMap) {
        String namespace = configMap.getNamespace();
        String name = configMap.getName();
        if (checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        ConfigMap in = converter.convert(configMap);

        ConfigMap created = client.configMaps()
                .inNamespace(namespace)
                .resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(created);
    }

    /**
     * 更新 configmap
     */
    @Override
    public ConfigMapDTO update(ConfigMapDTO configMap) {
        String namespace = configMap.getNamespace();
        String name = configMap.getName();
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        ConfigMap in = converter.convert(configMap);
        ConfigMap updated = client.configMaps()
                .inNamespace(namespace)
                .resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(updated);
    }

    /**
     * 检查 ConfigMap 资源是否存在。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     * @return 资源存在时为 true
     */
    public boolean checkExist(String namespace, String name) {
        ConfigMap existing = client.configMaps().inNamespace(namespace).withName(name).get();
        return existing != null;
    }

    /**
     * 删除指定的 ConfigMap 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.configMaps().inNamespace(namespace)
                .withName(name)
                .delete();
    }

    /**
     * 导出 YAML 格式的 ConfigMap 资源，序列化前移除 managedFields。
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
        ConfigMap configMap = client.configMaps()
                .inNamespace(namespace)
                .withName(name)
                .get();
        if (configMap != null && configMap.getMetadata() != null) {
            configMap.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(configMap);
    }

}
