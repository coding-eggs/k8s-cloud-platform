package com.coding.k8score.operations.snapshot;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassDTO;
import com.coding.k8score.converter.impl.snapshot.VolumeSnapshotClassConverter;
import com.coding.k8score.operations.ClusterOperations;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.ListOptions;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * VolumeSnapshotClass 操作（snapshot.storage.k8s.io/v1，集群级，只读）。
 * <p>快照类由组件安装（如 csi-driver-nfs）建出，平台不提供写入；写操作一律明确拒绝。
 */
@RequiredArgsConstructor
public class VolumeSnapshotClassOperations implements ClusterOperations<VolumeSnapshotClassDTO> {

    public final static String apiVersion = "snapshot.storage.k8s.io/v1";

    private static final CustomResourceDefinitionContext CRD = new CustomResourceDefinitionContext.Builder()
            .withGroup("snapshot.storage.k8s.io")
            .withVersion("v1")
            .withKind("VolumeSnapshotClass")
            .withPlural("volumesnapshotclasses")
            .withScope("Cluster")
            .build();

    private final KubernetesClient client;

    private final VolumeSnapshotClassConverter converter;

    /** 返回当前资源操作使用的 Kubernetes API 版本。 */
    @Override
    public String apiVersion() {
        return apiVersion;
    }

    /**
     * 按查询条件列出 VolumeSnapshotClass 资源。
     *
     * @param labelSelector 标签选择条件
     * @param fieldSelector 字段选择条件
     * @return 符合条件的资源列表
     */
    @Override
    public List<VolumeSnapshotClassDTO> list(String labelSelector, String fieldSelector) {
        ListOptions options = new ListOptions();
        if (StringUtils.hasText(labelSelector)) {
            options.setLabelSelector(labelSelector);
        }
        if (StringUtils.hasText(fieldSelector)) {
            options.setFieldSelector(fieldSelector);
        }
        List<GenericKubernetesResource> items = client.genericKubernetesResources(CRD)
                .list(options).getItems();
        return items.stream().map(converter::revert).toList();
    }

    /**
     * 按名称读取 VolumeSnapshotClass 资源。
     *
     * @param name 目标名称
     * @return 查得的资源信息
     */
    @Override
    public VolumeSnapshotClassDTO get(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        GenericKubernetesResource res = client.genericKubernetesResources(CRD).withName(name).get();
        return res == null ? null : converter.revert(res);
    }

    /**
     * 创建 VolumeSnapshotClass 资源。
     *
     * @return 创建操作的返回结果
     */
    @Override
    public VolumeSnapshotClassDTO create(VolumeSnapshotClassDTO resource) {
        throw readOnly();
    }

    /**
     * 更新 VolumeSnapshotClass 资源。
     *
     * @return 更新操作的返回结果
     */
    @Override
    public VolumeSnapshotClassDTO update(VolumeSnapshotClassDTO resource) {
        throw readOnly();
    }

    /**
     * 删除指定的 VolumeSnapshotClass 资源。
     *
     * @param name 目标名称
     */
    @Override
    public void delete(String name) {
        throw readOnly();
    }

    /**
     * 导出 YAML 格式的 VolumeSnapshotClass 资源，序列化前移除 managedFields。
     *
     * @param name 目标名称
     * @return 资源清单文本
     */
    @Override
    public String yaml(String name) {
        if (!StringUtils.hasText(name)) {
            throw new CloudPlatformException(EnumResponseType.SEARCH_K8S_REQUIRE_NAME_AND_NAMESPACE);
        }
        GenericKubernetesResource res = client.genericKubernetesResources(CRD).withName(name).get();
        if (res != null && res.getMetadata() != null) {
            res.getMetadata().setManagedFields(null);
        }
        return Serialization.asYaml(res);
    }

    private static CloudPlatformException readOnly() {
        return new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, "快照类在平台上只读");
    }

}
