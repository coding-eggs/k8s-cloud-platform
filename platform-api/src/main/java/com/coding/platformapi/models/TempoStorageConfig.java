package com.coding.platformapi.models;

import com.fasterxml.jackson.annotation.JsonIgnore;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * Tempo 的 MinIO 存储参数（管理集群）。
 *
 * <p>地址、桶、TLS 全是表单字段；凭证是 Secret 引用，平台在集群内把它转成
 * {@code platform-tempo-objstore}（key 为 {@code MINIO_ACCESS_KEY} / {@code MINIO_SECRET_KEY}）。
 *
 * <p>⚠️ Tempo 用**独立桶**，不与 Thanos 共用；不设前缀，block 直接写在桶根。
 */
@Schema(description = "Tempo 使用的对象存储配置")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class TempoStorageConfig {

    /** 用平台对象存储（默认）：地址、桶、凭据全部由平台解析/发放 */
    public static final String SOURCE_PLATFORM = "PLATFORM";
    /** 用外部地址：endpoint / 桶 / 凭证 Secret 由表单手填 */
    public static final String SOURCE_EXTERNAL = "EXTERNAL";

    /** 存储来源，首次安装默认使用平台对象存储。 */
    @Schema(description = "存储来源（PLATFORM / EXTERNAL），首次安装默认 PLATFORM")
    private String source;

    /** 平台模式下首次安装可指定归属租户，升级默认保留原租户。 */
    @Schema(description = "平台桶归属租户 ID，首次安装留空使用默认租户")
    private String tenantId;

    /** 只从平台台账或历史快照取得，不允许客户端通过提交桶 ID 改写绑定。 */
    @JsonIgnore
    @Schema(hidden = true)
    private String bucketId;

    /** MinIO 地址（host:port） */
    @Schema(description = "MinIO 地址（host:port）")
    private String endpoint;
    /** 表单和快照只保存一个桶名，平台生成的完整桶名仅用于 Helm。 */
    @Schema(description = "桶名，平台存储填逻辑名，外部存储填实际桶名，默认 tempo")
    private String bucketName;
    /** 含 access key / secret key 的 Secret */
    @Schema(description = "含 access key / secret key 的 Secret")
    private SecretRef credentialSecret;
    /** 自签证书 / HTTPS 时跳过证书校验 */
    @Schema(description = "自签证书 / HTTPS 时跳过证书校验")
    private boolean insecureSkipVerify;
    /**
     * 明文 HTTP（表单的「传输方式」选择）。
     * null = 按 endpoint 的 scheme 推断（兼容不带该字段的旧调用/快照）；表单总会显式下发。
     */
    @Schema(description = "明文 HTTP（表单的「传输方式」选择）")
    private Boolean plaintext;

    /** 指定外部存储的实际桶名和源 Secret，连接参数由调用方提供。 */
    public TempoStorageConfig(String endpoint, String bucketName, SecretRef credentialSecret,
                              boolean insecureSkipVerify, Boolean plaintext) {
        this.source = SOURCE_EXTERNAL;
        this.endpoint = endpoint;
        this.bucketName = bucketName;
        this.credentialSecret = credentialSecret;
        this.insecureSkipVerify = insecureSkipVerify;
        this.plaintext = plaintext;
    }
}
