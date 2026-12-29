package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.PersistentVolumeClaim;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import static com.coding.k8sserver.middleware.MiddlewareResources.deleteMetricsResources;
import static com.coding.k8sserver.middleware.MiddlewareResources.deleteQuietly;
import static com.coding.k8sserver.middleware.MiddlewareResources.requireCleanupComplete;

/**
 * Nacos 直接使用 Helm 管理实例，读取 StatefulSet 和 Chart 约定的资源。
 *
 * @param chart 当前服务使用的 Helm 发布执行器
 */
@Slf4j
record NacosLifecycle(NacosChartInstaller chart) implements MiddlewareLifecycle {
    static final String CODE = "nacos";

    @Override
    public void create(KubernetesClient client, MiddlewareCreateRequestDTO req) {
        // Helm 安装成功后才准备采集资源。
        chart.create(req);
        // 采集失败保留已安装的实例，只撤销本次已写入的采集资源。
        createNacosMetricsResources(client, req);
    }

    @Override
    public void scale(KubernetesClient client, MiddlewareScaleRequestDTO req) {
        if (Boolean.TRUE.equals(req.getMetricsEnabled())) {
            // 补开采集先通过 Helm upgrade 启用 actuator，沿用原有存储规格。
            chart.enableMetrics(req);
            // 发布成功后用实例坐标补齐 Service 和 ServiceMonitor，保留 Helm 升级使用的规格。
            createNacosMetricsResources(client, metricsRequest(req));
            return;
        }
        // 普通扩容仍由 Chart 执行器返回原有的不支持错误。
        chart.scale(req.getClusterId(), req.getCode());
    }

    @Override
    public void delete(KubernetesClient client, MiddlewareDeleteRequestDTO req) {
        // 卸载失败直接中断，只有成功后才清除采集资源和可选的数据卷。
        chart.delete(req.getClusterId(), req.getNamespace(), req.getName());
        // keepPvc 仅控制数据卷，采集资源始终跟随实例。
        boolean complete = deleteMetricsResources(client, req.getNamespace(), req.getName());
        if (!req.isKeepPvc()) {
            // 限定卷名的序号格式，避免删除相同前缀的其他实例卷。
            nacosPvcs(client, req.getNamespace(), req.getName())
                    .forEach(p -> client.persistentVolumeClaims().inNamespace(req.getNamespace())
                            .withName(p.getMetadata().getName()).delete());
        }
        // 采集资源有残留时保留平台实例，不将已卸载的 Helm 发布误报为卸载失败。
        requireCleanupComplete(complete);
    }

    @Override
    public MiddlewareInstanceLiveDTO detail(KubernetesClient client, MiddlewareDetailRequestDTO req) {
        MiddlewareInstanceLiveDTO out = new MiddlewareInstanceLiveDTO();
        List<String> warnings = new ArrayList<>();
        out.setWarnings(warnings);
        // Chart 没有实例 CR。按 Helm 标签找 Pod，按卷名找 PVC，并保留固定的服务名。
        return MiddlewareInstanceDetails.read(client, req, out, nacosPodSelector(req.getName()),
                () -> nacosPvcs(client, req.getNamespace(), req.getName()), "nacos-cs");
    }

    /** Chart 的服务名固定为 nacos-cs，StatefulSet 使用平台生成的 mw-nacos-… 实例名。 */
    @Override
    public List<MiddlewareStatusResultDTO> status(KubernetesClient client, MiddlewareStatusRequestDTO req) {
        List<MiddlewareStatusResultDTO> out = new ArrayList<>();
        for (String name : req.getNames()) {
            MiddlewareStatusResultDTO dto = new MiddlewareStatusResultDTO();
            dto.setName(name);
            StatefulSet sts = client.apps().statefulSets().inNamespace(req.getNamespace()).withName(name).get();
            if (sts == null) {
                dto.setStatus("FAILED");
                dto.setMessage("未找到 Nacos StatefulSet " + name);
                out.add(dto);
                continue;
            }
            List<Pod> pods = client.pods().inNamespace(req.getNamespace())
                    .withLabelSelector(nacosPodSelector(name)).list().getItems();
            long ready = pods.stream().filter(MiddlewareResources::podReady).count();
            dto.setReplicas(pods.size());
            dto.setReadyReplicas((int) ready);
            // 从首个可读取的容器镜像解析实际运行版本。
            dto.setVersion(MiddlewareAdapter.imageTag(MiddlewareAdapter.firstImage(pods)));
            // 期望副本数来自 StatefulSet，缺失时沿用通用状态判断。
            MiddlewareStatusEvaluator.Result verdict = MiddlewareStatusEvaluator.evaluate(pods.size(), ready,
                    sts.getSpec() == null ? null : sts.getSpec().getReplicas(), false, null);
            dto.setStatus(verdict.status());
            dto.setMessage(verdict.message());
            out.add(dto);
        }
        return out;
    }

    private static String nacosPodSelector(String name) {
        return "app.kubernetes.io/instance=" + name;
    }

    /** Chart 卷名固定为 data-<StatefulSet 名>-<序号>，不能把同前缀的其他卷一起展示或删除。 */
    private static List<PersistentVolumeClaim> nacosPvcs(KubernetesClient client, String namespace, String name) {
        Pattern volumeName = Pattern.compile("data-" + Pattern.quote(name) + "-[0-9]+");
        return client.persistentVolumeClaims().inNamespace(namespace).list().getItems().stream()
                .filter(p -> p.getMetadata() != null && p.getMetadata().getName() != null
                        && volumeName.matcher(p.getMetadata().getName()).matches())
                .toList();
    }

    /** 采集资源只使用名称、命名空间和实例标识，不重新下发原存储规格。 */
    private static MiddlewareCreateRequestDTO metricsRequest(MiddlewareScaleRequestDTO req) {
        MiddlewareCreateRequestDTO create = new MiddlewareCreateRequestDTO();
        create.setName(req.getName());
        create.setNamespace(req.getNamespace());
        create.setInstanceId(req.getInstanceId());
        create.setMetricsEnabled(true);
        return create;
    }

    /**
     * Nacos Chart 固定使用以下采集端口和路径。
     * 8848 + {@code /nacos/actuator/prometheus}（chart 里按开关打开 actuator 的 prometheus 端点）。
     */
    private void createNacosMetricsResources(KubernetesClient client, MiddlewareCreateRequestDTO req) {
        if (!Boolean.TRUE.equals(req.getMetricsEnabled())) {
            return;
        }
        MiddlewareAdapter.MetricsSpec spec = new MiddlewareAdapter.MetricsSpec(
                8848, "/nacos/actuator/prometheus", "http",
                nacosPodSelector(req.getName()));
        List<MiddlewareAdapter.CrSpec> made = new ArrayList<>();
        try {
            // 依次提交采集资源，只记录成功项供部分失败时撤销。
            for (MiddlewareAdapter.CrSpec s : MetricsResources.build(req, spec)) {
                client.genericKubernetesResources(s.context())
                        .inNamespace(req.getNamespace()).resource(s.resource())
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
                made.add(s);
            }
        } catch (RuntimeException e) {
            // 撤销已经创建的采集资源，保留安装或升级成功的 Helm 发布。
            made.forEach(s -> deleteQuietly(client, s.context(), req.getNamespace(),
                    s.resource().getMetadata().getName()));
            log.warn("Nacos 采集资源创建失败，业务指标将不可用，异常类型 {}", e.getClass().getSimpleName());
        }
    }
}
