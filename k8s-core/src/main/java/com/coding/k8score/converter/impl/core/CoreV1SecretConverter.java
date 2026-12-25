package com.coding.k8score.converter.impl.core;

import com.coding.k8score.converter.MetaUtil;

import com.coding.common.models.k8s.dto.SecretDTO;
import com.coding.k8score.converter.CommonConverter;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Secret ⇄ SecretDTO（基础表单字段：name/namespace/labels/type/data）。
 * 默认查询只返回键名和安全元数据，独立授权后才解码业务凭据。
 */
public class CoreV1SecretConverter implements CommonConverter<Secret, SecretDTO> {

    private static final String CERTIFICATE_NAME = "cert-manager.io/certificate-name";

    /** 生成用于展示的 Secret 副本。 */
    public static Secret displayCopy(Secret source) {
        if (source == null) {
            return null;
        }
        Secret copy = new SecretBuilder(source).build();
        if (copy.getMetadata() != null) {
            copy.getMetadata().setManagedFields(null);
        }

        Map<String, String> keys = new LinkedHashMap<>();
        if (source.getData() != null) {
            source.getData().keySet().forEach(key -> keys.put(key, "******"));
        }
        if (source.getStringData() != null) {
            source.getStringData().keySet().forEach(key -> keys.put(key, "******"));
        }
        copy.setData(keys);
        copy.setStringData(null);
        if (copy.getMetadata() == null) {
            return copy;
        }
        Map<String, String> annotations = source.getMetadata().getAnnotations();
        String name = annotations == null ? null : annotations.get(CERTIFICATE_NAME);
        LinkedHashMap<String, String> safe = new LinkedHashMap<String, String>();
        if (name != null) {
            safe.put(CERTIFICATE_NAME, name);
        }
        if (annotations != null) {
            for (String key : List.of("meta.helm.sh/release-name", "meta.helm.sh/release-namespace")) {
                if (annotations.get(key) != null) {
                    safe.put(key, annotations.get(key));
                }
            }
        }
        copy.getMetadata().setAnnotations(safe);
        return copy;
    }

    /**
     * 将 SecretDTO 转换为 集群资源对象。
     *
     * @param in 待转换的资源描述
     * @return 转换后的 Secret
     */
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

    /**
     * 将 Secret 转换为 平台资源视图。
     *
     * @param secret 集群返回的资源对象
     * @return 转换后的 SecretDTO，输入为空时返回 null
     */
    @Override
    public SecretDTO revert(Secret secret) {
        if (secret == null) {
            return null;
        }
        secret = displayCopy(secret);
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
        if (secret.getMetadata() != null) {
            dto.setResourceVersion(secret.getMetadata().getResourceVersion());
        }
        dto.setKeys(secret.getData().keySet().stream().sorted().toList());
        dto.setKeyCount(dto.getKeys().size());
        return dto;
    }

    /** 只在完成原值鉴权和用途检查后调用。 */
    public static SecretDTO reveal(Secret source) {
        SecretDTO result = new SecretDTO();
        result.setName(source.getMetadata().getName());
        if (source.getData() != null) {
            source.getData().forEach((key, raw) ->
                    result.getData().put(key, new String(Base64.getDecoder().decode(raw), StandardCharsets.UTF_8)));
        }
        return result;
    }
}
