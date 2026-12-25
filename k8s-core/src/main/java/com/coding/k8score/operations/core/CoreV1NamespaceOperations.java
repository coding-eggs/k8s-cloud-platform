package com.coding.k8score.operations.core;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.NamespaceDTO;
import com.coding.k8score.converter.impl.core.CoreV1NamespaceConverter;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 命名空间操作（core/v1，集群级资源）。平台级命名空间管理用，一律 admin client（由调用侧工厂决定）。
 */
@Slf4j
@RequiredArgsConstructor
public class CoreV1NamespaceOperations implements ClusterOperations<NamespaceDTO> {

    public final static String apiVersion = "v1";

    private final KubernetesClient client;

    private final CoreV1NamespaceConverter converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 按查询条件列出 Namespace 资源。
     *
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<NamespaceDTO> list(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<Namespace> items = client.namespaces().list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 按名称读取 Namespace 资源。
     *
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public NamespaceDTO get(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        return converter.revert(client.namespaces().withName(name).get());
    }

    /**
     * 创建 Namespace 资源，通过 Server-Side Apply 提交变更。
     *
     * @param dto 待写入的资源描述
     * @return 创建操作的返回结果
     */
    @Override
    public NamespaceDTO create(NamespaceDTO dto) {
        if (checkExist(dto.getName())) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        Namespace created = client.namespaces().resource(converter.convert(dto)).fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(created);
    }

    /**
     * 更新 Namespace 资源，通过 Server-Side Apply 提交变更。
     *
     * @param dto 待写入的资源描述
     * @return 更新操作的返回结果
     */
    @Override
    public NamespaceDTO update(NamespaceDTO dto) {
        Namespace live = client.namespaces().withName(dto.getName()).get();
        if (live == null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        Namespace in = converter.convertForUpdate(dto, live);
        Namespace updated = client.namespaces().resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(updated);
    }

    /**
     * 删除指定的 Namespace 资源。
     *
     * @param name 目标名称
     */
    @Override
    public void delete(String name) {
        if (!checkExist(name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.namespaces().withName(name).delete();
    }

    /**
     * 导出 YAML 格式的 Namespace 资源，序列化前移除 managedFields。
     *
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        Namespace ns = client.namespaces().withName(name).get();
        if (ns != null && ns.getMetadata() != null) {
            ns.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(ns);
    }

    /**
     * 检查 Namespace 资源是否存在。
     *
     * @param name 目标名称
     * @return 资源存在时为 true
     */
    public boolean checkExist(String name) {
        return client.namespaces().withName(name).get() != null;
    }
}
