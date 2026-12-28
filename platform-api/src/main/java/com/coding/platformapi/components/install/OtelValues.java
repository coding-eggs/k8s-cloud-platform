package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.OtelObjects;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.models.EsConfig;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.SecretRef;
import com.coding.platformapi.models.TempoStorageConfig;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.install.InstallSupport.asInt;
import static com.coding.platformapi.components.install.InstallSupport.asString;

/** OTel 和 Tempo 的模板、回填字段和持久化约束，平台新发放的凭据不进入这些转换。 */
final class OtelValues {

    private OtelValues() {
    }

    /** 已安装的 Tempo 使用 StatefulSet 卷模板，升级前核对存储类和容量是否仍与成功快照一致。 */
    static void validateTempoPersistence(List<ReleaseSpec> releases, PlatformComponentOperation lastSuccess) {
        if (lastSuccess == null) {
            return; // 首次安装
        }
        // 以最近一次成功记录中同名 release 的卷配置为准，失败尝试不参与比较。
        Map<String, Map<String, Object>> previous = InstallHistory.parseSnapshot(lastSuccess.getValuesSnapshot());
        for (ReleaseSpec release : releases) {
            if (!"tempo".equals(release.chartCode())) {
                continue;
            }
            Map<String, Object> prevValues = previous.get(release.releaseName());
            if (prevValues == null) {
                continue;
            }
            if (!(prevValues.get("persistence") instanceof Map<?, ?> before)
                    || !(release.contractValues().get("persistence") instanceof Map<?, ?> after)) {
                continue;
            }
            // StatefulSet 的已有卷模板只允许沿用原存储类和容量。
            requireUnchangedVolume(before, after);
        }
    }

    /** 只核对两次都显式声明的字段，兼容未记录存储类的旧快照。 */
    private static void requireUnchangedVolume(Map<?, ?> before, Map<?, ?> after) {
        for (String key : List.of("storageClassName", "size")) {
            Object oldValue = before.get(key);
            Object newValue = after.get(key);
            if (oldValue != null && newValue != null && !oldValue.equals(newValue)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "Tempo 的持久化（存储类/容量）在已安装的实例上不能修改："
                                + "StatefulSet 的 volumeClaimTemplates 不可变。"
                                + "扩容请直接调整 PVC，换存储类需要重建 Tempo");
            }
        }
    }

    /** 先补充模板变量，再给最后一次 Operator 发布生成采集对象。 */
    static List<ReleaseSpec> resolve(List<ReleaseSpec> releases, Map<String, String> context, OtelInstallRequest otel,
                                     String physicalBucket) {
        context.put("tempo.endpoint", otel.getTempoEndpoint());
        // 将表单中的采样百分比换成 OTel 使用的比例，例如 25 转为 0.25。
        context.put("otel.sampling", samplingRatio(otel.getSamplingPercentage()));
        if (otel.getTempoStorage() != null) {
            // Tempo 的 S3 地址只保留主机和端口，传输协议由单独的配置项控制。
            context.put("tempo.minio.endpoint", tempoMinioHost(otel.getTempoStorage().getEndpoint()));
            // 平台模式使用本次核对过的台账全名，外部模式直接使用用户指定的桶名。
            context.put("tempo.minio.bucket", physicalBucket);
        }
        EsConfig es = otel.getEs();
        if (es != null) {
            context.put("otel.es.endpoint", es.getEndpoint());
        }

        // Instrumentation/collector 只下发给**最后一个** otel-operator release（第二遍）；
        // 第一遍带上 CR 会在 Helm Build 阶段找不到 CRD
        int lastOtelOperator = -1;
        for (int i = 0; i < releases.size(); i++) {
            if ("otel-operator".equals(releases.get(i).chartCode())) {
                lastOtelOperator = i;
            }
        }

        List<ReleaseSpec> out = new ArrayList<>();
        for (int i = 0; i < releases.size(); i++) {
            ReleaseSpec r = releases.get(i);
            Map<String, Object> values = r.contractValues();
            if (i == lastOtelOperator) {
                Map<String, Object> copy = new LinkedHashMap<>(values);
                OtelObjects.GatewayResources resources = new OtelObjects.GatewayResources(
                        otel.getGatewayCpuRequest(), otel.getGatewayMemoryRequest(),
                        otel.getGatewayCpuLimit(), otel.getGatewayMemoryLimit());
                // 分开传入 Tempo 模式与 ES 证书开关，避免把布尔值渲染为模板字符串。
                copy.put("extraObjects", OtelObjects.build(Boolean.TRUE.equals(otel.getLogsEnabled()),
                        otel.getGatewayReplicas(), otel.getTempoTlsMode(), resources,
                        es != null && es.isInsecureSkipVerify()));
                values = copy;
            }
            // Tempo 保留期按表单注入（chart 默认只有 24h）
            if ("tempo".equals(r.chartCode())) {
                Map<String, Object> copy = new LinkedHashMap<>(values);
                @SuppressWarnings("unchecked")
                Map<String, Object> tempo = new LinkedHashMap<>(
                        (Map<String, Object>) copy.getOrDefault("tempo", Map.of()));
                tempo.put("retention", otel.getTempoRetention());
                copy.put("tempo", tempo);
                values = copy;
            }
            // 保留每个 Chart 的占位符策略，并将传输开关写为布尔值。
            ReleaseSpec resolved = InstallValues.resolveRelease(r, values, context);
            if ("tempo".equals(r.chartCode()) && otel.getTempoStorage() != null) {
                // Go 的 YAML 解析要求这两个开关为布尔值，必须在字符串占位符渲染完成后写入。
                applyTempoS3Security(resolved.contractValues(), otel.getTempoStorage());
            }
            out.add(resolved);
        }
        return out;
    }

    /** Tempo 的 s3.endpoint 只接受 host:port；带 {@code http://} 前缀表示明文，其余按 HTTPS */
    static String tempoMinioHost(String endpoint) {
        String value = endpoint == null ? "" : endpoint.trim();
        if (value.startsWith("http://")) {
            return value.substring("http://".length());
        }
        if (value.startsWith("https://")) {
            return value.substring("https://".length());
        }
        return value;
    }

    /**
     * Tempo 的 S3 传输方式必须在占位符解析后写**布尔值**（ValueTemplate 只会产出字符串，
     * 而 Go 的 YAML 解析不认字符串布尔）。
     *
     * <p>{@code insecure}：明文 HTTP —— 由表单的「传输方式」选择（{@code plaintext}）决定；
     * 否则 HTTPS。{@code tls_insecure_skip_verify}：表单的「跳过 TLS 校验」开关，用于自签证书。
     */
    @SuppressWarnings("unchecked")
    private static void applyTempoS3Security(Map<String, Object> values, TempoStorageConfig storage) {
        if (!(values.get("tempo") instanceof Map<?, ?> tempo)
                || !(tempo.get("storage") instanceof Map<?, ?> store)
                || !(store.get("trace") instanceof Map<?, ?> trace)
                || !(trace.get("s3") instanceof Map<?, ?> s3)) {
            return;
        }
        Map<String, Object> mutable = (Map<String, Object>) s3;
        mutable.put("insecure", Boolean.TRUE.equals(storage.getPlaintext()));
        mutable.put("tls_insecure_skip_verify", storage.isInsecureSkipVerify());
    }

    /** 10 -> "0.1"；5 -> "0.05"；100 -> "1"（Instrumentation 的 sampler.argument 是字符串） */
    private static String samplingRatio(Integer percentage) {
        return BigDecimal.valueOf(percentage)
                .divide(BigDecimal.valueOf(100))
                .stripTrailingZeros()
                .toPlainString();
    }

    /** 保存采集、网关、Tempo 和 ES 的回填字段，涉及凭据时只写入 Secret 引用。 */
    static Map<String, Object> otelSnapshot(OtelInstallRequest otel) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("tempoEndpoint", otel.getTempoEndpoint());
        out.put("samplingPercentage", otel.getSamplingPercentage());
        out.put("gatewayReplicas", otel.getGatewayReplicas());
        out.put("logsEnabled", Boolean.TRUE.equals(otel.getLogsEnabled()));
        out.put("tempoRetention", otel.getTempoRetention());
        out.put("tempoTlsMode", otel.getTempoTlsMode());
        // collector 网关的资源（表单可改）：编辑表单要能回填
        out.put("gatewayCpuRequest", otel.getGatewayCpuRequest());
        out.put("gatewayMemoryRequest", otel.getGatewayMemoryRequest());
        out.put("gatewayCpuLimit", otel.getGatewayCpuLimit());
        out.put("gatewayMemoryLimit", otel.getGatewayMemoryLimit());
        if (otel.getTempoStorage() != null) {
            TempoStorageConfig s = otel.getTempoStorage();
            Map<String, Object> t = new LinkedHashMap<>();
            t.put("source", s.getSource());
            t.put("bucketName", s.getBucketName());
            if (TempoStorageConfig.SOURCE_PLATFORM.equals(s.getSource())) {
                // 逻辑名可以跨租户重复，后续操作必须校验原租户及同一条桶记录。
                t.put("tenantId", s.getTenantId());
                t.put("bucketId", s.getBucketId());
            }
            t.put("endpoint", s.getEndpoint());
            // 平台和外部存储都只保存 Secret 名与命名空间，未配置引用时记录空对象。
            t.put("credentialSecret", secretRefSnapshot(s.getCredentialSecret()));
            t.put("insecureSkipVerify", s.isInsecureSkipVerify());
            t.put("plaintext", s.getPlaintext());
            out.put("tempoStorage", t);
        }
        if (otel.getEs() != null) {
            EsConfig e = otel.getEs();
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("endpoint", e.getEndpoint());
            // ES 与对象存储共用同一引用格式，快照不展开 Secret 内容。
            m.put("credentialSecret", secretRefSnapshot(e.getCredentialSecret()));
            m.put("insecureSkipVerify", e.isInsecureSkipVerify());
            out.put("es", m);
        }
        return out;
    }

    private static Map<String, Object> secretRefSnapshot(SecretRef ref) {
        if (ref == null) {
            return Map.of();
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("namespace", ref.getNamespace());
        m.put("name", ref.getName());
        return m;
    }

    /** 只从历史对象恢复表单字段，旧记录缺少的值由本次配方补齐。 */
    static OtelInstallRequest otelOf(Object previous) {
        if (!(previous instanceof Map<?, ?> map)) {
            return null;
        }
        OtelInstallRequest out = new OtelInstallRequest();
        out.setTempoEndpoint(asString(map.get("tempoEndpoint")));
        out.setSamplingPercentage(asInt(map.get("samplingPercentage")));
        out.setGatewayReplicas(asInt(map.get("gatewayReplicas")));
        out.setLogsEnabled(map.get("logsEnabled") instanceof Boolean b ? b : null);
        // 快照里缺这两个字段时（老记录）会回落到默认值 —— 但新快照必须读，否则
        // 「只改了别的表单项、otel 没下发」时会悄悄把保留期/TLS 模式重置（2026-10-30 补）
        out.setTempoRetention(asString(map.get("tempoRetention")));
        out.setTempoTlsMode(asString(map.get("tempoTlsMode")));
        out.setGatewayCpuRequest(asString(map.get("gatewayCpuRequest")));
        out.setGatewayMemoryRequest(asString(map.get("gatewayMemoryRequest")));
        out.setGatewayCpuLimit(asString(map.get("gatewayCpuLimit")));
        out.setGatewayMemoryLimit(asString(map.get("gatewayMemoryLimit")));
        // 恢复存储来源、唯一的表单桶名以及服务端保存的桶绑定。
        out.setTempoStorage(tempoStorageOf(map.get("tempoStorage")));
        // 恢复日志导出地址和 ES 凭据引用，供下次启用日志采集时使用。
        out.setEs(esOf(map.get("es")));
        return out;
    }

    /** 发证前还要在目标集群中核实托管桶的身份。 */
    private static TempoStorageConfig tempoStorageOf(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        TempoStorageConfig out = new TempoStorageConfig();
        out.setSource(asString(map.get("source")));
        out.setBucketName(asString(map.get("bucketName")));
        out.setTenantId(asString(map.get("tenantId")));
        out.setBucketId(asString(map.get("bucketId")));
        out.setEndpoint(asString(map.get("endpoint")));
        out.setCredentialSecret(secretRefOf(map.get("credentialSecret")));
        out.setInsecureSkipVerify(Boolean.TRUE.equals(map.get("insecureSkipVerify")));
        out.setPlaintext(map.get("plaintext") instanceof Boolean b ? b : null);
        return out;
    }

    /** 保留日志关闭时填过的地址、凭据引用和证书校验开关。 */
    private static EsConfig esOf(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        EsConfig out = new EsConfig();
        out.setEndpoint(asString(map.get("endpoint")));
        out.setCredentialSecret(secretRefOf(map.get("credentialSecret")));
        // 只有未记录开关的旧快照沿用跳过校验的历史行为，显式 false 必须保留。
        out.setInsecureSkipVerify(!map.containsKey("insecureSkipVerify")
                || Boolean.TRUE.equals(map.get("insecureSkipVerify")));
        return out;
    }

    private static SecretRef secretRefOf(Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        return new SecretRef(asString(map.get("namespace")), asString(map.get("name")));
    }
}
