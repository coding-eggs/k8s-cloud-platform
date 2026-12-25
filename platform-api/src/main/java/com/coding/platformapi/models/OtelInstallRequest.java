package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/**
 * OTel 组件的安装参数（{@code otel-operator} recipe 的 {@code otel} 字段）。
 *
 * <p>Tempo 地址两个画像都要；Tempo 存储只在 MANAGEMENT（{@code tempoInstall}）；
 * ES 只在打开日志时必填。
 */
@Schema(description = "OpenTelemetry 组件安装参数")
@Data
@NoArgsConstructor
@AllArgsConstructor
public class OtelInstallRequest {
    /** collector 的 traces 导出目标（gRPC host:port；管理集群默认 Tempo 集群内地址） */
    @Schema(description = "collector 的 traces 导出目标（gRPC host:port；管理集群默认 Tempo 集群内地址）")
    private String tempoEndpoint;
    /** 采样率百分比（1..100，默认 10） */
    @Schema(description = "采样率百分比（1..100，默认 10）")
    private Integer samplingPercentage;
    /** collector Deployment 副本数（1..10，默认 1） */
    @Schema(description = "collector Deployment 副本数（1..10，默认 1）")
    private Integer gatewayReplicas;
    /** 是否打开应用日志（OTel logs → ES） */
    @Schema(description = "是否打开应用日志（OTel logs → ES）")
    private Boolean logsEnabled;
    /** Tempo 的 traces 保留期（Go duration，如 168h；默认 7 天） */
    @Schema(description = "Tempo 的 traces 保留期（Go duration，如 168h；默认 7 天）")
    private String tempoRetention;
    /** collector → Tempo 的传输模式：plaintext / tls / tls-skip-verify */
    @Schema(description = "collector → Tempo 的传输模式：plaintext / tls / tls-skip-verify")
    private String tempoTlsMode;
    /** collector gateway 的资源限制（四个 quantity；空 = 平台默认 200m / 256Mi → 1 / 1Gi） */
    @Schema(description = "collector gateway 的资源限制（四个 quantity；空 = 平台默认 200m / 256Mi → 1 / 1Gi）")
    private String gatewayCpuRequest;
    @Schema(description = "网关内存请求量")
    private String gatewayMemoryRequest;
    @Schema(description = "网关 CPU 上限")
    private String gatewayCpuLimit;
    @Schema(description = "网关内存上限")
    private String gatewayMemoryLimit;
    /** Tempo 的 MinIO 参数（仅 MANAGEMENT） */
    @Schema(description = "Tempo 的 MinIO 参数（仅 MANAGEMENT）")
    private TempoStorageConfig tempoStorage;
    /** ES 参数（logsEnabled 时必填） */
    @Schema(description = "ES 参数（logsEnabled 时必填）")
    private EsConfig es;
}
