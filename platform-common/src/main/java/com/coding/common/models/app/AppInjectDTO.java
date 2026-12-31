package com.coding.common.models.app;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * 注入到组件环境变量里的一条。{@code value} 与 {@code secretName} 互斥：
 * 凭据永远走 Secret 引用，密码/令牌不会以明文出现在渲染清单里。
 */
@Schema(description = "注入应用组件的环境变量配置")
@Data
public class AppInjectDTO {

    @Schema(description = "注入的环境变量名")
    private String name;

    /** 普通值；引用 Secret 时为 null */
    @Schema(description = "普通值；引用 Secret 时为 null")
    private String value;

    @Schema(description = "Secret 名称")
    private String secretName;

    @Schema(description = "Secret 中的数据键")
    private String secretKey;

    /** true：{@code value} 含 {@code $(_REF_n)}，渲染时必须直接写进容器 env（不进 ConfigMap）。 */
    @Schema(description = "true：value 含 $(_REF_n)，渲染时必须直接写进容器 env（不进 ConfigMap）")
    private boolean inline;

    /**
     * 构造直接提供值的注入项。
     *
     * @param name 容器中要设置的环境变量名
     * @param value 直接写入该环境变量的普通值
     */
    public static AppInjectDTO value(String name, String value) {
        AppInjectDTO d = new AppInjectDTO();
        d.setName(name);
        d.setValue(value);
        return d;
    }

    /**
     * 构造从 Secret 读取值的注入项。
     *
     * @param name 容器中要设置的环境变量名
     * @param secretName 提供变量值的 Secret 名称
     * @param secretKey 从该 Secret 读取的数据键
     */
    public static AppInjectDTO secret(String name, String secretName, String secretKey) {
        AppInjectDTO d = new AppInjectDTO();
        d.setName(name);
        d.setSecretName(secretName);
        d.setSecretKey(secretKey);
        return d;
    }
}
