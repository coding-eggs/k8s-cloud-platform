package com.coding.k8score.operations.rbac;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8score.converter.CommonConverter;
import com.coding.common.models.k8s.dto.ServiceAccountDTO;
import com.coding.k8score.operations.NamespacedOperations;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.ServiceAccount;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.List;

/** 通过 Kubernetes 客户端管理 ServiceAccount 资源。 */
@Slf4j
@RequiredArgsConstructor
public class CoreV1ServiceAccountOperations implements NamespacedOperations<ServiceAccountDTO> {

    public final static String apiVersion = "v1";

    private final KubernetesClient client;
    private final CommonConverter<ServiceAccount, ServiceAccountDTO> converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 查询 ServiceAccount 列表，支持 namespace、labelSelector（原样透传）过滤（namespace 为空则查询所有）
     */
    @Override
    public List<ServiceAccountDTO> list(String namespace, String labelSelector, String fieldSelector) {
        String ns = StringUtils.hasText(namespace) ? namespace : "";
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<ServiceAccount> sas = client.serviceAccounts().inNamespace(ns).list(options).getItems();
        return sas.stream().map(converter::revert).toList();
    }

    /**
     * 跨全部命名空间列举（平台侧；本实例必须是 admin client，见 {@link NamespacedOperations#listAll}）。
     * <p>返回的每个 item 自带其所在 namespace —— converter 从 metadata 取，本方法<b>不做</b>统一回填。
     */
    @Override
    public List<ServiceAccountDTO> listAll(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<ServiceAccount> sas = client.serviceAccounts().inAnyNamespace().list(options).getItems();
        return sas.stream().map(converter::revert).toList();
    }

    /**
     * 查询单个 ServiceAccount
     */
    @Override
    public ServiceAccountDTO get(String namespace, String name) {
        if (!StringUtils.hasText(namespace) || !StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        ServiceAccount sa = client.serviceAccounts()
                .inNamespace(namespace)
                .withName(name)
                .get();
        return converter.revert(sa);
    }

    /**
     * 创建 ServiceAccount 资源，通过 Server-Side Apply 提交变更。
     *
     * @param dto 待写入的资源描述
     * @return 创建操作的返回结果
     */
    @Override
    public ServiceAccountDTO create(ServiceAccountDTO dto) {
        String namespace = dto.getNamespace();
        String name = dto.getName();
        if (checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        ServiceAccount in = converter.convert(dto);
        ServiceAccount created = client.serviceAccounts()
                .inNamespace(namespace)
                .resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(created);
    }

    /**
     * 更新 ServiceAccount 资源，通过 Server-Side Apply 提交变更。
     *
     * @param dto 待写入的资源描述
     * @return 更新操作的返回结果
     */
    @Override
    public ServiceAccountDTO update(ServiceAccountDTO dto) {
        String namespace = dto.getNamespace();
        String name = dto.getName();
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        ServiceAccount in = converter.convert(dto);
        ServiceAccount updated = client.serviceAccounts()
                .inNamespace(namespace)
                .resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(updated);
    }

    private boolean checkExist(String namespace, String name) {
        ServiceAccount existing = client.serviceAccounts().inNamespace(namespace).withName(name).get();
        return existing != null;
    }

    /**
     * 删除指定的 ServiceAccount 资源。
     *
     * @param namespace 资源所属的命名空间
     * @param name 目标名称
     */
    @Override
    public void delete(String namespace, String name) {
        if (!checkExist(namespace, name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.serviceAccounts()
                .inNamespace(namespace)
                .withName(name)
                .delete();
    }

    /**
     * 导出 YAML 格式的 ServiceAccount 资源，序列化前移除 managedFields。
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
        ServiceAccount sa = client.serviceAccounts()
                .inNamespace(namespace)
                .withName(name)
                .get();
        if (sa != null && sa.getMetadata() != null) {
            sa.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(sa);
    }

}