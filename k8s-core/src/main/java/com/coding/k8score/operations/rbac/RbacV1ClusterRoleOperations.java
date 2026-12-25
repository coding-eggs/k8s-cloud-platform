package com.coding.k8score.operations.rbac;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.k8score.converter.CommonConverter;
import com.coding.common.models.k8s.dto.ClusterRoleDTO;
import com.coding.k8score.operations.ClusterOperations;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.api.model.rbac.ClusterRole;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.List;

/** 通过 Kubernetes 客户端管理 ClusterRole 资源。 */
@Slf4j
@RequiredArgsConstructor
public class RbacV1ClusterRoleOperations implements ClusterOperations<ClusterRoleDTO> {

    public final static String apiVersion = "rbac.authorization.k8s.io/v1";

    private final KubernetesClient client;
    private final CommonConverter<ClusterRole, ClusterRoleDTO> converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 查询 ClusterRole 列表（集群级资源，不支持 namespace 过滤）；labelSelector 原样透传
     */
    @Override
    public List<ClusterRoleDTO> list(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }

        List<ClusterRole> clusterRoles = client.rbac().clusterRoles().list(options).getItems();
        return clusterRoles.stream().map(converter::revert).toList();
    }

    /**
     * 查询单个 ClusterRole（集群级资源）
     */
    @Override
    public ClusterRoleDTO get(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        ClusterRole clusterRole = client.rbac().clusterRoles().withName(name).get();
        return converter.revert(clusterRole);
    }

    /**
     * 创建 ClusterRole 资源，通过 Server-Side Apply 提交变更。
     *
     * @param dto 待写入的资源描述
     * @return 创建操作的返回结果
     */
    @Override
    public ClusterRoleDTO create(ClusterRoleDTO dto) {
        String name = dto.getName();
        if (checkExist(name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        ClusterRole in = converter.convert(dto);
        ClusterRole created = client.rbac().clusterRoles().resource(in).fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(created);
    }

    /**
     * 更新 ClusterRole 资源，通过 Server-Side Apply 提交变更。
     *
     * @param dto 待写入的资源描述
     * @return 更新操作的返回结果
     */
    @Override
    public ClusterRoleDTO update(ClusterRoleDTO dto) {
        String name = dto.getName();
        if (!checkExist(name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        ClusterRole in = converter.convert(dto);
        ClusterRole updated = client.rbac().clusterRoles().resource(in)
                .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        return converter.revert(updated);
    }

    /**
     * 删除指定的 ClusterRole 资源。
     *
     * @param name 目标名称
     */
    @Override
    public void delete(String name) {
        if (!checkExist(name)) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        client.rbac().clusterRoles().withName(name).delete();
    }

    /**
     * 导出 YAML 格式的 ClusterRole 资源，序列化前移除 managedFields。
     *
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        ClusterRole clusterRole = client.rbac().clusterRoles().withName(name).get();
        if (clusterRole != null && clusterRole.getMetadata() != null) {
            clusterRole.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(clusterRole);
    }

    private boolean checkExist(String name) {
        ClusterRole existing = client.rbac().clusterRoles().withName(name).get();
        return existing != null;
    }

}