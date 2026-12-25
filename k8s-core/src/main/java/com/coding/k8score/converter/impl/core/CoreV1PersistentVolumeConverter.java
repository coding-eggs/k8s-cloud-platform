package com.coding.k8score.converter.impl.core;

import com.coding.common.models.k8s.dto.PersistentVolumeDTO;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.util.QuantityUtil;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.ObjectMetaBuilder;
import io.fabric8.kubernetes.api.model.PersistentVolume;
import io.fabric8.kubernetes.api.model.PersistentVolumeSpec;
import io.fabric8.kubernetes.api.model.Quantity;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * core/v1 版本的 PersistentVolume DTO 转换器（集群级资源）。平台侧只读，供 PVC 详情查看绑定的 PV。
 */
public class CoreV1PersistentVolumeConverter implements CommonConverter<PersistentVolume, PersistentVolumeDTO> {

    /**
     * 将 PersistentVolumeDTO 转换为 集群资源对象。
     *
     * @param dto 待转换的资源描述
     * @return 转换后的 PersistentVolume
     */
    @Override
    public PersistentVolume convert(PersistentVolumeDTO dto) {
        // 平台侧不暴露 PV 写操作；此方法仅为满足接口，按 DTO 字段最小重建。
        PersistentVolumeSpec spec = new PersistentVolumeSpec();
        spec.setAccessModes(dto.getAccessModes());
        spec.setStorageClassName(dto.getStorageClassName());
        spec.setPersistentVolumeReclaimPolicy(dto.getReclaimPolicy());
        if (dto.getCapacity() != null) {
            Map<String, Quantity> capacity = new LinkedHashMap<>();
            capacity.put("storage", QuantityUtil.fromBase(dto.getCapacity()));
            spec.setCapacity(capacity);
        }
        PersistentVolume pv = new PersistentVolume();
        pv.setMetadata(new ObjectMetaBuilder().withName(dto.getName()).withLabels(dto.getLabels()).build());
        pv.setSpec(spec);
        return pv;
    }

    /**
     * 将 PersistentVolume 转换为 平台资源视图。
     *
     * @param pv 集群返回的资源对象
     * @return 转换后的 PersistentVolumeDTO，输入为空时返回 null
     */
    @Override
    public PersistentVolumeDTO revert(PersistentVolume pv) {
        if (pv == null) {
            return null;
        }
        PersistentVolumeDTO dto = new PersistentVolumeDTO();
        ObjectMeta metadata = pv.getMetadata();
        if (metadata != null) {
            dto.setName(metadata.getName());
            dto.setLabels(metadata.getLabels() != null ? Map.copyOf(metadata.getLabels()) : Map.of());
            if (metadata.getCreationTimestamp() != null) {
                dto.setCreationTime(metadata.getCreationTimestamp());
            }
        }
        PersistentVolumeSpec spec = pv.getSpec();
        if (spec != null) {
            if (spec.getCapacity() != null && spec.getCapacity().get("storage") != null) {
                dto.setCapacity(QuantityUtil.toBase(spec.getCapacity().get("storage")));
            }
            dto.setAccessModes(spec.getAccessModes());
            dto.setStorageClassName(spec.getStorageClassName());
            dto.setReclaimPolicy(spec.getPersistentVolumeReclaimPolicy());
            if (spec.getClaimRef() != null) {
                dto.setClaimNamespace(spec.getClaimRef().getNamespace());
                dto.setClaimName(spec.getClaimRef().getName());
                dto.setClaimUid(spec.getClaimRef().getUid());
            }
        }
        if (pv.getStatus() != null) {
            dto.setPhase(pv.getStatus().getPhase());
        }
        return dto;
    }

}
