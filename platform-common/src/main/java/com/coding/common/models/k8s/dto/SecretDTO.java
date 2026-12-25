package com.coding.common.models.k8s.dto;

import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Secret DTO（基础表单字段）。
 * data 值为明文，base64 编解码在 k8s-core 转换器内完成。
 */
@Data
@EqualsAndHashCode(callSuper = true)
public class SecretDTO extends BaseResources {

    /** Secret 类型（Opaque / tls / kubernetes.io/dockerconfigjson …），缺省 Opaque；创建后不可变 */
    private String type = "Opaque";

    /** 写入只提交新增、替换的键。仅独立查看接口返回原值。 */
    @ToString.Exclude
    private Map<String, String> data = new LinkedHashMap<>();
    private List<String> removedKeys;
    private List<String> keys;
    private Integer keyCount;
    private String resourceVersion;
    private String purpose;

    /** 不可变：true 后 data 不可再修改（仅可改标签等 metadata）；一旦为 true 无法改回 false */
    private Boolean immutable;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    private String creationTime;

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/secrets";
    }

}
