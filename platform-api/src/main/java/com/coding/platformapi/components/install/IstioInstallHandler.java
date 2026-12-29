package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.GatewayListenerDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.platformapi.components.HboneWindows;
import com.coding.platformapi.components.IngressPortPool;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.IstioHttpsInstallRequest;
import com.coding.platformapi.services.IngressListenerSync;
import com.coding.platformapi.services.IngressPortService;
import com.coding.platformapi.services.NodePortAllocator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.coding.platformapi.components.install.InstallSupport.asInt;
import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.isBlank;

/** 解析 Istio 网关表单，检查端口池与 HBONE 参数，发布成功后按顺序写入证书、网关和追踪规则。 */
@Component("istio")
@RequiredArgsConstructor
@Slf4j
public final class IstioInstallHandler implements ComponentInstallHandler {

    private final K8sComponentClient client;
    private final IngressPortService ingressPorts;
    private final NodePortAllocator nodePortAllocator;
    private final IngressListenerSync ingressListeners;
    private final InstallTelemetry telemetry;

    @Override
    public Prepared prepareInputs(InstallForm form) {
        InstallHistory history = form.history();
        // 只有成功记录可以继承网关的域名和证书引用，失败快照不能启用 HTTPS。
        IstioHttps https = resolveIstioHttps(form.request(),
                history.lastSuccess() == null ? null : istioHttpsOf(history.platformInputs()));
        return new IstioInstall(https);
    }

    /** 网关设置用于重放，上传的证书只在安装成功后传给执行面。 */
    @RequiredArgsConstructor
    private final class IstioInstall implements Prepared {
        private final IstioHttps https;
        // 每次 prepareInputs 创建独立实例，发布前预检和发布后写入共用这一份渲染结果。
        private List<GatewayListenerDTO> listeners;

        @Override
        public List<ReleaseSpec> configureReleases(InstallForm form, InstallValues values, List<ReleaseSpec> merged) {
            // 先检查应用端口占用，禁止缩小端口池时遗漏正在使用的端口。
            validateIngressPortPool(form.request().getClusterId(), merged);
            // 再核对网格 HTTP/2 的流窗口、连接窗口和并发流配置。
            validateHboneWindows(merged);
            return merged;
        }

        @Override
        public List<ReleaseSpec> resolveValues(List<ReleaseSpec> releases, Map<String, String> variables) {
            List<ReleaseSpec> resolved = InstallValues.resolve(releases, variables);
            // 从解析后的端口表生成监听，参数错误在保存操作记录及发布 Helm 之前返回。
            listeners = GatewayValues.externalGatewayListeners(resolved);
            if (listeners.isEmpty() && (https.settings() != null || GatewayValues.allowedListenerLabels(resolved) != null)) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "应用端口池或应用 HTTPS 依赖 external-gateway，请至少保留一条监听");
            }
            return resolved;
        }

        @Override
        public void configureSpec(ReleaseInstallSpecDTO spec) {
            if ("istio-gateway".equals(spec.getChartCode())) {
                spec.setGatewayListeners(listeners);
            }
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            AppGatewayHttps.Settings istioHttps = https.settings();
            if (istioHttps != null) {
                // HTTPS 设置用于后续重放，快照仅保存域名和证书 Secret 名。
                platform.put("istioHttps", Map.of("hostname", istioHttps.hostname(),
                        "secretName", istioHttps.secretName()));
            }
        }

        @Override
        public String afterInstall(InstallTask task) {
            String clusterId = task.clusterId();
            if (https.requested() != null) {
                // 显式提交 HTTPS 配置时导入证书或核对已有 Secret，沿用历史设置时跳过。
                applyCertificate(clusterId, https);
            }
            // 先按端口表配置网关。启用 HTTPS 时写入失败会阻止后续监听和追踪同步。
            String gatewayNote = applyGateway(clusterId, listeners, GatewayValues.allowedListenerLabels(task.releases()),
                    https.settings());
            if (https.changed()) {
                // 仅域名或 Secret 名改变时同步各命名空间的监听，同名 Secret 换证无需同步。
                syncHttpsListeners(clusterId);
            }
            // 追踪规则绑定应用网关，采样率取 OTel 最近一次成功配置。
            telemetry.applyIngressTelemetry(task, null);
            return gatewayNote;
        }
    }

    /** 只读取非敏感的两个字段，旧快照没有该配置时保持原有 HTTP / TCP 安装路径。 */
    public static AppGatewayHttps.Settings istioHttpsOf(Map<String, Object> platform) {
        if (!(platform.get("istioHttps") instanceof Map<?, ?> m)) {
            return null;
        }
        try {
            return new AppGatewayHttps.Settings(asString(m.get("hostname")), asString(m.get("secretName")));
        } catch (IllegalArgumentException invalidSnapshot) {
            return null;
        }
    }

    /**
     * requested 仅供异步安装下发证书，快照与 Helm 都不得接收它。
     *
     * @param settings HTTPS 设置
     * @param requested 安装请求中的 HTTPS 配置
     * @param changed 配置是否发生变更
     */
    private record IstioHttps(AppGatewayHttps.Settings settings, IstioHttpsInstallRequest requested, boolean changed) {
        @Override
        public String toString() {
            return "IstioHttps[changed=" + changed + "]";
        }
    }

    /** 核对网关 HTTPS 配置与证书信息。 */
    private IstioHttps resolveIstioHttps(ComponentApplyRequest req, AppGatewayHttps.Settings previous) {
        IstioHttpsInstallRequest input = req.getIstioHttps();
        if (input == null) {
            return new IstioHttps(previous, null, false);
        }
        // 只修改域名或 Secret 名时，另一项沿用上次设置，首次配置则取默认值。
        AppGatewayHttps.Settings fallback = previous == null ? AppGatewayHttps.DEFAULTS : previous;
        AppGatewayHttps.Settings settings;
        try {
            settings = new AppGatewayHttps.Settings(
                    input.getHostname() == null ? fallback.hostname() : input.getHostname(),
                    input.getSecretName() == null ? fallback.secretName() : input.getSecretName());
        } catch (IllegalArgumentException invalidName) {
            throw new CloudPlatformException(EnumResponseType.ERROR, invalidName.getMessage());
        }
        boolean upload = !isBlank(input.getTlsCert());
        boolean hasKey = !isBlank(input.getTlsKey());
        if (upload != hasKey) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "网关 HTTPS 证书和私钥必须同时提供或同时留空");
        }
        if (upload && !AppGatewayHttps.DEFAULTS.secretName().equals(settings.secretName())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "只允许导入到专用 Secret " + AppGatewayHttps.DEFAULTS.secretName() + "，其他 Secret 请直接引用");
        }
        IstioHttpsInstallRequest requested = new IstioHttpsInstallRequest(settings.hostname(), settings.secretName(),
                upload ? input.getTlsCert() : null, upload ? input.getTlsKey() : null);
        // 仅比较域名和 Secret 名，同名 Secret 内换证无需重新同步监听器。
        return new IstioHttps(settings, requested, !settings.equals(previous));
    }

    /** 提交前保护已有应用入口，并检查网关将占用的 NodePort。 */
    private void validateIngressPortPool(String clusterId, List<ReleaseSpec> releases) {
        ReleaseSpec gateway = releases.stream()
                .filter(r -> "external-gateway".equals(r.releaseName()))
                .findFirst().orElse(null);
        if (gateway == null) {
            return;
        }
        // 从最终网关配置中读取应用端口池，停用端口池时也要检查已有应用的端口占用。
        IngressPortService.PortRange pool = IngressPortPool.fromValues(gateway.contractValues());
        // 从旧快照和新表单合并后的端口表读取本次要校验的行。
        List<Map<String, Object>> rows = GatewayValues.portRows(gateway);
        // 应用端口池不能与网关端口表中的 Service 端口或 NodePort 重叠。
        IngressPortPool.assertNoOverlap(pool, rows);
        // 缩小或停用端口池前，检查是否会让仍在使用的应用端口落到池外。
        List<PlatformIngressPort> stranded = ingressPorts.activeOutside(clusterId, pool);
        if (stranded != null && !stranded.isEmpty()) {
            String detail = stranded.stream()
                    .map(p -> p.getAppId() + " / " + p.getServiceKey() + " / " + p.getPort())
                    .collect(Collectors.joining("；"));
            throw new CloudPlatformException(EnumResponseType.NODE_PORT_CONFLICT,
                    (pool == null ? "不能停用应用端口池：" : "新的应用端口池范围之外")
                            + "还有应用在用的端口（应用 / 服务 / 端口）：" + detail
                            + "。请先修改这些服务的对外暴露方式");
        }
        // 池内 nodePort = port。普通端口行只有显式填写的 nodePort 才会占用指定端口。
        LinkedHashSet<Integer> fixed = new LinkedHashSet<Integer>();
        for (Map<String, Object> row : rows) {
            Integer port = asInt(row.get("nodePort"));
            if (port != null && port > 0) {
                fixed.add(port);
            }
        }
        // 排除网关自身的占用后，核对端口池和固定 NodePort 是否已被其他资源预留。
        nodePortAllocator.checkGatewayPorts(clusterId, gateway.namespace(), gateway.releaseName(), pool, fixed);
    }

    /** 网格 HBONE 缓冲窗口：配错会让服务在看视频这类场景下卡死（2026-11-12 实测），下发前拒 */
    private static void validateHboneWindows(List<ReleaseSpec> releases) {
        for (ReleaseSpec r : releases) {
            // 在所有固定参数合并完成后，按实际下发的窗口和流数量校验。
            String problem = HboneWindows.violation(
                    r.releaseName(), r.contractValues());
            if (problem != null) {
                throw new CloudPlatformException(EnumResponseType.ERROR, problem);
            }
        }
    }

    /** 执行面校验或导入 HTTPS 证书，失败时只向操作记录返回固定提示。 */
    private void applyCertificate(String clusterId, IstioHttps https) {
        try {
            // 同时传入域名、Secret 名和本次提交的证书材料，未上传时由执行面核对已有 Secret。
            client.applyIstioHttps(clusterId, https.settings(),
                    https.requested().getTlsCert(), https.requested().getTlsKey());
        } catch (RuntimeException failure) {
            // 错误响应可能夹带证书内容。异步操作只记录固定提示，不保留原始异常链。
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "Istio 已安装，但网关 HTTPS 证书检查或导入失败，请核对域名、Secret 与证书和私钥", failure);
        }
    }

    /** 将网关绑定到入口服务。缺少 HTTPS 设置时，监听配置失败仍允许继续安装后联动。 */
    private String applyGateway(String clusterId, List<GatewayListenerDTO> listeners, Map<String, String> labels,
                                AppGatewayHttps.Settings settings) {
        try {
            // 表单已确认仅保留 Service，清理 Istio 静态监听时仍须保留 Harbor 的 HTTPS 入口。
            if (listeners.isEmpty()) {
                return client.clearExternalGatewayListeners(clusterId, "istio")
                        ? null : "Istio 旧监听未清理，请检查 external-gateway 后重试";
            }
            // 启用应用 HTTPS 时同步写入域名和证书引用，未启用时只下发端口与准入标签。
            boolean applied = settings == null
                    ? client.ensureExternalGateway(clusterId, "istio-system", "external-gateway", "external-gateway",
                            listeners, labels)
                    : client.ensureExternalGateway(clusterId, "istio-system", "external-gateway", "external-gateway",
                            listeners, labels, settings);
            if (applied) {
                return null;
            }
            log.warn("集群 {} 下发 external-gateway 时 Gateway API CRD 未就绪", clusterId);
        } catch (RuntimeException failure) {
            // 上游错误可能包含完整资源或证书信息，只记录故障类别。
            log.warn("集群 {} 下发 external-gateway 失败，异常类型 {}", clusterId, failure.getClass().getSimpleName());
        }
        // 沿用历史 HTTPS 设置时也要求网关下发成功，否则保留 Helm 成功并在操作记录中提示用户。
        if (settings != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Istio 已安装，但 external-gateway HTTPS 配置下发失败，请核对 Gateway API 和端口表");
        }
        return "Istio 已安装，但 external-gateway 监听未同步，请核对 Gateway API、入口 Service 和端口表后重试";
    }

    /** 尝试同步所有使用 HTTPS 的命名空间，最后汇总失败数。 */
    private void syncHttpsListeners(String clusterId) {
        int failed = 0;
        // 只同步已使用网关 HTTPS 的命名空间，失败后继续处理其他命名空间。
        for (String ns : ingressPorts.httpsNamespaces(clusterId)) {
            try {
                // 用更新后的 HTTPS 设置同步该命名空间的 ListenerSet。
                ingressListeners.sync(clusterId, ns);
            } catch (RuntimeException failure) {
                // 某个命名空间失败不应阻塞其他命名空间换证，也不把上游错误正文写入操作记录。
                failed++;
                log.warn("集群 {} 命名空间 {} 更新 HTTPS ListenerSet 失败", clusterId, ns);
            }
        }
        if (failed > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "网关 HTTPS 配置已写入，但有 " + failed + " 个命名空间的 ListenerSet 同步失败，请重试本次 Istio 操作");
        }
    }
}
