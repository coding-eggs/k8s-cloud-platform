package com.coding.k8score.converter.impl.core;

import com.coding.k8score.converter.MetaUtil;

import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.k8score.converter.CommonConverter;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Secret ⇄ SecretDTO（基础表单字段：name/namespace/labels/type/data）。
 * 普通 Secret 查询时解码回明文。平台托管的证书 Secret 只展示数据键和关联证书名。
 */
public class CoreV1SecretConverter implements CommonConverter<Secret, SecretDTO> {

    private static final String CERTIFICATE_NAME = "cert-manager.io/certificate-name";

    private static boolean managedCertificate(Secret secret) {
        var meta = secret.getMetadata();
        return meta != null && meta.getLabels() != null
                && "cert-manager".equals(meta.getLabels().get("platform.coding/managed-by"));
    }

    /** DTO 与只读 YAML 共用同一脱敏规则。不能修改客户端缓存，也不能将注解中保存的原始清单返回给用户。 */
    public static Secret displayCopy(Secret source) {
        if (source == null) return null;
        Secret copy = new SecretBuilder(source).build();
        if (copy.getMetadata() != null) copy.getMetadata().setManagedFields(null);
        if (!managedCertificate(source)) return copy;

        Map<String, String> keys = new LinkedHashMap<>();
        if (source.getData() != null) source.getData().keySet().forEach(key -> keys.put(key, "******"));
        if (source.getStringData() != null) source.getStringData().keySet().forEach(key -> keys.put(key, "******"));
        copy.setData(keys);
        copy.setStringData(null);
        var annotations = source.getMetadata().getAnnotations();
        String name = annotations == null ? null : annotations.get(CERTIFICATE_NAME);
        copy.getMetadata().setAnnotations(name == null ? null : Map.of(CERTIFICATE_NAME, name));
        return copy;
    }

    @Override
    public Secret convert(SecretDTO in) {
        return new SecretBuilder()
                .withNewMetadata()
                    .withName(in.getName())
                    .withNamespace(in.getNamespace())
                    .withLabels(in.getLabels())
                .endMetadata()
                .withType(in.getType())
                //明文交给 apiserver 做 base64，避免平台侧重复编码
                .withStringData(in.getData())
                .withImmutable(in.getImmutable())
                .build();
    }

    @Override
    public SecretDTO revert(Secret secret) {
        if (secret == null) return null;
        boolean managed = managedCertificate(secret);
        if (managed) secret = displayCopy(secret);
        SecretDTO dto = new SecretDTO();
        if (secret.getMetadata() != null) {
            dto.setName(secret.getMetadata().getName());
            dto.setNamespace(secret.getMetadata().getNamespace());
            dto.setLabels(secret.getMetadata().getLabels());
            dto.setAnnotations(MetaUtil.annotations(secret.getMetadata()));
            dto.setOwnerReferences(MetaUtil.ownerRefs(secret.getMetadata()));
            if (secret.getMetadata().getCreationTimestamp() != null) {
                dto.setCreationTime(secret.getMetadata().getCreationTimestamp());
            }
        }
        dto.setType(secret.getType());
        dto.setImmutable(secret.getImmutable());
        if (managed) {
            dto.setData(secret.getData());
            return dto;
        }
        Map<String, String> data = new LinkedHashMap<>();
        if (secret.getData() != null) {
            secret.getData().forEach((key, value) ->
                    data.put(key, new String(Base64.getDecoder().decode(value), StandardCharsets.UTF_8)));
        }
        dto.setData(data);
        return dto;
    }

}
