package com.coding.platformapi.components.install;

import com.coding.platformapi.components.DeepMerge;
import com.coding.platformapi.components.MonitoringStorage;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.components.ValueTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.install.InstallSupport.putPath;

/**
 * 当前发布批次的合并输入。重试时可清理本次解析的快照，不改变已入库记录。
 *
 * @param editable 本次提交且经过组件筛选的可编辑项，允许为空
 * @param previous 以发布名为键的历史参数
 */
public record InstallValues(Map<String, Object> editable, Map<String, Map<String, Object>> previous) {

    @Override
    public String toString() {
        return "InstallValues[已隐藏参数]";
    }

    /**
     * 合并 values：recipe 可编辑默认值 &lt; 上次快照 &lt; 本次用户值 &lt; 契约值（**深合并**）。
     * 可编辑字段的 key 是路径形式（如 {@code prometheus.prometheusSpec.retention}），
     * 先转成嵌套 Map 再合并；契约值永远最后压，不能被历史值或用户值覆盖。
     */
    public List<ReleaseSpec> merge(List<ReleaseSpec> releases) {
        List<ReleaseSpec> out = new ArrayList<>();
        for (ReleaseSpec r : releases) {
            // extraObjects 是“本次请求重建”的对象（TektonConfig / OTel CR），不能从历史快照继承：
            // 两遍同名 release 的快照会互相覆盖，继承下来会把 CR 塞进只装 CRD 的第一遍
            Map<String, Object> prev = new LinkedHashMap<>(
                    previous.getOrDefault(r.releaseName(), Map.of()));
            prev.remove("extraObjects");
            // 用历史快照覆盖配方默认值，保留用户上次的选择。
            Map<String, Object> merged = DeepMerge.merge(pathNested(r, r.editableValues()), prev);
            // 本次表单只能覆盖当前 release 允许编辑的字段。
            merged = DeepMerge.merge(merged, pathNested(r, editable));
            // 平台固定参数最后合并，防止被历史配置或本次输入覆盖。
            merged = DeepMerge.merge(merged, r.contractValues());
            if ("external-gateway".equals(r.releaseName())) {
                // 旧快照的端口行缺少 listener 时，按配方默认行补齐网关监听配置。
                merged = GatewayValues.withGatewayListenerDefaults(merged, pathNested(r, r.editableValues()));
            }
            // 保留主发布和执行模式，避免把 Istio 版本记成 Gateway API 版本或让超大 CRD 退回 Helm。
            out.add(r.withContractValues(merged));
        }
        return out;
    }

    /**
     * 可编辑字段按路径声明，这里转成嵌套 Map —— 只接受 recipe 声明过的 key。
     *
     * <p><b>空值 / 空串跳过</b>：StorageClass 的空串表示"跟随集群默认存储类"，而
     * {@code storageClassName: ""} 在 K8s 里是「不用动态供给」，会装出一个永远 Pending 的 PVC。
     */
    private static Map<String, Object> pathNested(ReleaseSpec r, Map<String, Object> source) {
        if (source == null) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : r.editableValues().keySet()) {
            Object value = source.get(key);
            if (value == null || (value instanceof String s && s.isBlank())) {
                continue;
            }
            // 容器环境变量只能是字符串：chart 写成 value: "{{ $val }}"，数字到了 Helm 是 float64，
            // 大数会被渲染成 1.048576e+06（进程读不懂）。整数原样转成字符串
            if (isEnvKey(key) && value instanceof Number n && n.doubleValue() == Math.rint(n.doubleValue())) {
                value = String.valueOf(n.longValue());
            }
            // 将监控节点选择转换为标签映射，避免把 kubernetes.io/hostname 中的点当作路径分隔符。
            putPath(out, key, MonitoringStorage.chartValue(key, value));
        }
        return out;
    }

    /** values 里的容器环境变量（{@code env.X} / {@code pilot.env.X}） */
    private static boolean isEnvKey(String key) {
        return key.startsWith("env.") || key.contains(".env.");
    }

    /** 普通发布依次替换模板变量，保留主发布标识、应用版本及下发模式。 */
    static List<ReleaseSpec> resolve(List<ReleaseSpec> releases, Map<String, String> variables) {
        List<ReleaseSpec> out = new ArrayList<>();
        for (ReleaseSpec release : releases) {
            // 每条 Chart 独立声明遇到非平台占位符时是否原样保留。
            out.add(resolveRelease(release, release.contractValues(), variables));
        }
        return out;
    }

    /** 使用本次的参数副本渲染，避免覆盖配方内共享的默认值。 */
    @SuppressWarnings("unchecked")
    static ReleaseSpec resolveRelease(ReleaseSpec release, Map<String, Object> values, Map<String, String> variables) {
        // 由每个发布的策略决定是否保留未知占位符，例如 Tempo 需要在容器启动时读取存储凭据。
        Map<String, Object> resolved = (Map<String, Object>) ValueTemplate.resolve(
                values, variables, release.preserveUnknownPlaceholders());
        return release.withContractValues(resolved);
    }
}
