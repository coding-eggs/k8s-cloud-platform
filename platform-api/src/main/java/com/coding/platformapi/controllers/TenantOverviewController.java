package com.coding.platformapi.controllers;

import com.coding.platformapi.models.overview.ScopeSummaryView;
import com.coding.platformapi.services.overview.ScopeSummaryService;
import com.coding.common.models.k8s.dto.NamespaceStatEntry;
import com.coding.common.models.k8s.dto.TenantOverviewDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.metrics.dto.MetricSeriesResponse;
import com.coding.platformapi.models.TenantOverviewRequest;
import com.coding.common.security.AuthContext;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.security.TenantContextResolver;
import com.coding.platformapi.services.TenantOverviewService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 租户概览（一页一 controller：租户概览页 ↔ 本类）。
 * <p><b>范围</b>取自分配表（{@link TenantOverviewService}），<b>事实</b>取自各命名空间切片；曲线走
 * {@link MetricsService}（与 {@code ClusterController} 对集群指标的做法一致 —— controller 同时持有
 * 快照服务与指标服务）。
 *
 * <p><b>生效租户</b>：每个方法首行用 {@link TenantContextResolver#requireContext} 裁决 ——
 * 自管轨锁定 token 租户（传别人的 tenantId 直接 {@code TENANT_MISMATCH}），代管轨（平台管理员）必须显式传。
 * 授权由 seed 行的 ANY-of 放行：{@code tenant:overview:view}（租户族）/ {@code platform:allocation:list}（平台族）。
 */
@Tag(name = "租户概览", description = "租户概览首屏快照 / 资源明细 / CPU·内存用量曲线")
@RestController
@RequestMapping("/tenant/overview")
@RequiredArgsConstructor
public class TenantOverviewController {

    private final TenantOverviewService overviewService;
    private final ScopeSummaryService scopeSummaryService;
    private final MetricsService metricsService;
    private final TenantContextResolver ctx;
    private final AuthContext auth;

    /**
     * 租户概览快照。
     *
     * @param req 租户概览请求
     * @return 统一响应，数据类型为 TenantOverviewDTO
     */
    @PostMapping
    @Operation(summary = "租户概览快照",
            description = "按命名空间采样，汇总成功的数据并标注失败原因。明细与概览权限一致时一并返回。")
    public ResponseData<TenantOverviewDTO> overview(@RequestBody TenantOverviewRequest req) {
        // 概览要求显式选择租户，令牌自带租户时必须与所选租户一致。
        String tid = ctx.requireContext(tokenTenantId(), req.getTenantId());
        return new ResponseData<>(overviewService.overview(tid));
    }

    /**
     * 租户概览计数卡。
     *
     * @param req 租户概览请求
     * @return 统一响应，数据类型为 ScopeSummaryView
     */
    @PostMapping("/summary")
    @Operation(summary = "租户概览计数卡", description = "应用 / 中间件 / CI / 告警计数（无读权限的块为 null）+ 命名空间数 / 成员数；生效租户裁决同 /tenant/overview")
    public ResponseData<ScopeSummaryView> summary(@RequestBody TenantOverviewRequest req) {
        // 汇总前先核对令牌租户与请求租户，避免按未确认的范围统计。
        String tid = ctx.requireContext(tokenTenantId(), req.getTenantId());
        return new ResponseData<>(scopeSummaryService.tenant(tid));
    }

    /**
     * 租户概览资源明细（per-namespace）。
     *
     * @param req 租户概览请求
     * @return 封装在统一响应中的 NamespaceStatEntry 列表
     */
    @PostMapping("/breakdown")
    @Operation(summary = "租户概览资源明细（per-namespace）",
            description = "每行回带 clusterId + quotaState（配额三档判定在后端一处）；与 /tenant/overview 同源，两边数字一致")
    public ResponseData<List<NamespaceStatEntry>> breakdown(@RequestBody TenantOverviewRequest req) {
        // 明细与概览使用相同的租户核对规则，平台代管也需明确指定租户。
        String tid = ctx.requireContext(tokenTenantId(), req.getTenantId());
        return new ResponseData<>(overviewService.breakdown(tid));
    }

    /**
     * 租户 CPU 用量曲线（核）。
     *
     * @param req 租户概览请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/cpu")
    @Operation(summary = "租户 CPU 用量曲线（核）",
            description = "按租户命名空间集合聚合的**一条**「租户合计」曲线；clusterId 缺省=租户全部集群，传则限定到该集群")
    public ResponseData<MetricSeriesResponse> cpuMetrics(@RequestBody TenantOverviewRequest req) {
        // 先核对请求中的租户，再查该租户的命名空间分配。
        String tid = ctx.requireContext(tokenTenantId(), req.getTenantId());
        // CPU 查询按集群分别限定命名空间，避免合并其他集群的同名空间。
        return new ResponseData<>(metricsService.tenantCpu(tid, scope(tid, req.getClusterId()), req.getStart(), req.getEnd()));
    }

    /**
     * 租户内存用量曲线（字节）。
     *
     * @param req 租户概览请求
     * @return 指标序列响应
     */
    @PostMapping("/metrics/memory")
    @Operation(summary = "租户内存用量曲线（字节）",
            description = "同 /metrics/cpu，单位为字节")
    public ResponseData<MetricSeriesResponse> memoryMetrics(@RequestBody TenantOverviewRequest req) {
        // 租户身份必须与请求一致，平台代管时由请求明确给出目标租户。
        String tid = ctx.requireContext(tokenTenantId(), req.getTenantId());
        // 内存查询沿用该租户的集群分配关系，指定集群没有分配时传空列表。
        return new ResponseData<>(metricsService.tenantMemory(tid, scope(tid, req.getClusterId()), req.getStart(), req.getEnd()));
    }

    /**
     * 曲线的取数作用域：租户的 (集群 → 该集群下本租户的命名空间)，只在这里查一次（走 {@link TenantOverviewService}
     * 的分配表读法，与快照/明细同源，不在两处各查一次）。**成对**给出而非两个扁平列表 —— 逐集群按各自的 ns 集合过滤，
     * 避免同名 ns 归属别的租户时被并进来（R12）。{@code clusterId} 非空 → 只取该集群。
     */
    private Map<String, List<String>> scope(String tenantId, String clusterId) {
        Map<String, List<String>> byCluster = overviewService.allocationsByCluster(tenantId);
        if (StringUtils.hasText(clusterId)) {
            return Map.of(clusterId, byCluster.getOrDefault(clusterId, List.of()));
        }
        return byCluster;
    }

    /** token 内租户身份（自管用户）；admin/base token 无 tenantInfo → null（代管）。写法同 {@code TenantController}。 */
    private String tokenTenantId() {
        TokenUserInfo info = auth.current();
        return (info != null && info.getTenantInfo() != null) ? info.getTenantInfo().getTenantId() : null;
    }
}
