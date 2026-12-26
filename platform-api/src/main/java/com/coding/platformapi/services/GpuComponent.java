package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ComponentHealth;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO.Controller;
import com.coding.platformapi.models.ComponentStatusDTO;

import java.util.List;

/** 将 GPU 实时探测投影到组件状态及安装结果摘要。 */
public final class GpuComponent {
    private GpuComponent() {}

    /** 将 GPU 探测结果投影到组件状态。 */
    static void project(ComponentStatusDTO row, GpuOperatorPreflightDTO p) {
        row.setGpuPreflight(p);
        // 先展示实时安装阻断原因，后续再根据控制器和发布归属确定运行状态。
        row.setGpuBlockReason(GpuOperatorPolicy.helmBlock(p));
        row.setState(ClusterComponentService.UNKNOWN);
        if (p == null) {
            row.setDetail("无法读取跨命名空间预检");
            return;
        }
        if (!p.getControllers().isEmpty()) {
            // 组件列表只展示首个控制器，详情摘要仍统计全部控制器。
            projectController(row, p.getControllers().getFirst());
        } else if ("ABSENT".equals(p.getOperatorOwnership())) {
            row.setState(ClusterComponentService.NOT_INSTALLED);
        } else if ("PLATFORM".equals(p.getReleaseOwnership()) || "EXTERNAL".equals(p.getReleaseOwnership())) {
            // 安装记录仍在但没有控制器时，标为异常并给出缺失的工作负载。
            row.setState(ClusterComponentService.UNHEALTHY);
            row.setHealthIssues(List.of(new ComponentHealth.Issue("WORKLOAD", "检测到 Helm 安装记录，但未找到 GPU Operator 控制器。")));
            row.setCoreServices(List.of(new ComponentHealth.Workload("GPU Operator", "gpu-operator",
                    "deployment", null, null, row.getHealthIssues())));
        }
        // 汇总所有节点的可用性和驱动信息，外部发布不展示平台安装的 Chart 版本。
        row.setDetail(summary(p));
        if (!"PLATFORM".equals(p.getReleaseOwnership())) {
            row.setInstalledChartVersion(null);
        }
    }

    /** 以控制器探测结果为准，区分副本已就绪但更新未完成和无法确认副本状态的情况。 */
    private static void projectController(ComponentStatusDTO row, Controller c) {
        row.setNamespace(c.getNamespace());
        row.setWorkloadKind("deployment");
        row.setWorkloadName(c.getName());
        row.setVersion(c.getVersion());
        row.setDesired(c.getDesiredReplicas());
        row.setReady(c.getReadyReplicas() == null ? 0 : c.getReadyReplicas());
        if (Boolean.FALSE.equals(c.getReady())) {
            if (row.getDesired() != null && row.getDesired() > 0 && row.getReady() >= row.getDesired()) {
                row.setHealthIssues(List.of(new ComponentHealth.Issue("PENDING", "副本已就绪，控制器尚未完成更新或可用性检查。")));
            } else if (!GpuOperatorPolicy.CODE.equals(c.getNamespace()) || row.getDesired() == null) {
                row.setHealthIssues(List.of(new ComponentHealth.Issue("UNKNOWN",
                        "控制器 " + c.getNamespace() + "/" + c.getName() + " 未就绪，请查看 GPU 预检与部署事件。")));
            }
        }
        if (c.getReady() != null) {
            row.setState(Boolean.TRUE.equals(c.getReady())
                    ? ClusterComponentService.HEALTHY : ClusterComponentService.UNHEALTHY);
        }
        // 位于其他命名空间的控制器单独列出，保留它实际使用的命名空间和健康提示。
        if (!GpuOperatorPolicy.CODE.equals(c.getNamespace())) {
            row.setCoreServices(List.of(new ComponentHealth.Workload(c.getName(), c.getNamespace(),
                    "deployment", row.getReady(), row.getDesired(), row.getHealthIssues() == null
                    ? List.of() : row.getHealthIssues())));
        }
    }

    /** 汇总控制器、设备节点、驱动和 NFD 的探测结果。 */
    public static String summary(GpuOperatorPreflightDTO p) {
        long ready = p.getControllers().stream().filter(c -> Boolean.TRUE.equals(c.getReady())).count();
        return "控制器 " + p.getControllers().size() + " 个，就绪 " + ready + " 个，已发现 GPU 节点 " + count(p.getDiscoveredGpuNodes())
                + "，已上报设备节点 " + count(p.getReportedGpuNodes()) + "，在线可用节点 " + count(p.getAvailableGpuNodes())
                + "；已观测到 Operator 驱动就绪的节点 " + p.getNodes().stream().filter(n -> n.getDriver() != null
                        && "OPERATOR".equals(n.getDriver().getObserved())).count()
                + "；按标签跳过驱动 " + p.getNodes().stream().filter(n -> Boolean.TRUE.equals(n.getSkipDriver())).count()
                + " 个节点；独立 DRA 驱动 " + p.getPluginState() + "，NFD " + p.getNfdOwnership();
    }

    private static String count(Integer value) { return value == null ? "未知" : value.toString(); }
}
