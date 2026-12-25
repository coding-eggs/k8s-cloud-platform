package com.coding.k8score.converter.impl.core;

import com.coding.k8score.converter.MetaUtil;

import com.coding.common.models.k8s.dto.ConfigMapDTO;
import com.coding.k8score.converter.CommonConverter;
import io.fabric8.kubernetes.api.model.ConfigMap;
import io.fabric8.kubernetes.api.model.ConfigMapBuilder;

/**
 * ConfigMap ⇄ ConfigMapDTO（基础表单字段：name/namespace/labels/data）
 */
public class CoreV1ConfigMapConverter implements CommonConverter<ConfigMap, ConfigMapDTO> {

    /**
     * 将 ConfigMapDTO 转换为 集群资源对象。
     *
     * @param in 待转换的资源描述
     * @return 转换后的 ConfigMap
     */
    @Override
    public ConfigMap convert(ConfigMapDTO in) {
        return new ConfigMapBuilder()
                .withNewMetadata()
                    .withName(in.getName())
                    .withNamespace(in.getNamespace())
                    .withLabels(in.getLabels())
                .endMetadata()
                .withData(in.getData())
                .withBinaryData(in.getBinaryData())
                .withImmutable(in.getImmutable())
                .build();
    }

    /**
     * 将 ConfigMap 转换为 平台资源视图。
     *
     * @param cm 集群返回的资源对象
     * @return 转换后的 ConfigMapDTO，输入为空时返回 null
     */
    @Override
    public ConfigMapDTO revert(ConfigMap cm) {
        if (cm == null) {
            return null;
        }
        ConfigMapDTO dto = new ConfigMapDTO();
        if (cm.getMetadata() != null) {
            dto.setName(cm.getMetadata().getName());
            dto.setNamespace(cm.getMetadata().getNamespace());
            dto.setLabels(cm.getMetadata().getLabels());
            dto.setAnnotations(MetaUtil.annotations(cm.getMetadata()));
            dto.setOwnerReferences(MetaUtil.ownerRefs(cm.getMetadata()));
            if (cm.getMetadata().getCreationTimestamp() != null) {
                dto.setCreationTime(cm.getMetadata().getCreationTimestamp());
            }
        }
        dto.setData(cm.getData());
        dto.setBinaryData(cm.getBinaryData());
        dto.setImmutable(cm.getImmutable());
        return dto;
    }

}
