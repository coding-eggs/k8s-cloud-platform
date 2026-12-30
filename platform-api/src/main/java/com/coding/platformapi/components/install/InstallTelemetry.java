package com.coding.platformapi.components.install;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.OtelInstallRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.Map;

/** OTel 和 Istio 共用的入口追踪联动，支持任意安装顺序。 */
@Component
@RequiredArgsConstructor
@Slf4j
public final class InstallTelemetry {

    static final int DEFAULT_OTEL_SAMPLING = 10;

    private final PlatformComponentOperationMapper mapper;
    private final K8sComponentClient client;

    /**
     * OTel 组件的采样率（上次成功快照的 {@code __platform.otel.samplingPercentage}）；
     * 没有记录 → 默认 10。waypoint/ingress 的 Telemetry 用它，保证应用与网格采样一致。
     */
    public int otelSamplingPercentage(String clusterId) {
        // 最新成功动作是卸载时不再沿用旧采样率，失败或在途操作仍不覆盖生效值。
        Map<String, Object> platform = InstallHistory.platformInputsOf(
                InstallHistory.installation(mapper.selectLatestSuccess(clusterId, "otel-operator")));
        if (platform.get("otel") instanceof Map<?, ?> m && m.get("samplingPercentage") instanceof Number n) {
            return n.intValue();
        }
        return DEFAULT_OTEL_SAMPLING;
    }

    /** OTel 和 Istio 谁后安装，谁就补齐入口追踪。网关或 Telemetry CRD 缺失时跳过。 */
    void applyIngressTelemetry(InstallTask task, OtelInstallRequest otel) {
        String clusterId = task.clusterId();
        try {
            // 采样率优先取本次表单，其次取 OTel 最近一次成功配置，缺省为 10%。
            int sampling = otel != null && otel.getSamplingPercentage() != null
                    ? otel.getSamplingPercentage() : otelSamplingPercentage(clusterId);
            // 追踪配置绑定 external-gateway，缺少目标资源时不影响安装结果。
            if (!client.applyOtelTelemetry(clusterId, "istio-system",
                    "platform-tracing-ingress", "external-gateway", sampling, true)) {
                log.info("集群 {} 的 ingress gateway / Telemetry CRD 未就绪，跳过 ingress tracing",
                        clusterId);
            }
        } catch (Exception e) {
            log.warn("组件 {} 安装成功但 ingress Telemetry 下发失败（不影响操作结果）",
                    task.id(), FailureDiagnostics.diagnostic(e));
        }
    }
}
