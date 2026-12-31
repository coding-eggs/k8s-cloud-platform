package com.coding.platformapi.controllers;

import com.coding.common.models.system.ResponseData;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.trace.TraceDetailDTO;
import com.coding.platformapi.trace.TraceSearchRequest;
import com.coding.platformapi.trace.TraceService;
import com.coding.platformapi.trace.TraceSummaryDTO;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 链路追踪（平台自研视图的数据面）：查询管理集群的 Tempo。
 *
 * <p>数据源是中心 Tempo（业务集群的 collector 回传到这里）；查询按 {@code cluster.name} /
 * {@code service.name} 过滤。页面与接口都只绑定平台管理员（见 V2026_10_19_2）。
 */
@Tag(name = "链路追踪", description = "查询 Tempo 的 trace 列表与详情（平台管理员）")
@RestController
@RequestMapping("/traces")
@RequiredArgsConstructor
public class TraceController {

    private final TraceService traces;
    private final AuthContext auth;

    /**
     * 按集群/服务/时间查 trace 列表。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 TraceSummaryDTO 列表
     */
    @PostMapping("/search")
    @Operation(summary = "按集群/服务/时间查 trace 列表",
            description = "TraceQL 过滤 resource.cluster.name / resource.service.name；缺省最近 1 小时，limit ≤ 200。"
                    + "租户用户由后端按分配表追加命名空间条件")
    public ResponseData<List<TraceSummaryDTO>> search(@RequestBody(required = false) TraceSearchRequest body) {
        // 无查询体时沿用默认搜索条件，仍由登录身份中的租户限定可见范围。
        return new ResponseData<>(traces.search(
                body == null ? new TraceSearchRequest() : body, auth.hatTenantId()));
    }

    /**
     * 查询当前访问范围内的链路服务名，供页面下拉选择。
     *
     * @param clusterName 集群名称
     * @param namespace 资源所属的命名空间
     * @param tenantId 请求指定的租户标识，登录身份已限定租户时以身份为准
     * @param start 查询起点的 Unix 时间戳，单位为秒，缺省时取结束时间前一小时
     * @param end 查询终点的 Unix 时间戳，单位为秒，缺省时取当前时间
     * @return 当前查询范围内的服务名列表
     */
    @GetMapping("/services")
    @Operation(summary = "某集群下出现过的服务名（Tempo 标签值，供页面下拉）",
            description = "service.name 是 OTel 的服务名（平台默认写工作负载名），不是 K8s Service 对象")
    public ResponseData<List<String>> services(@RequestParam(required = false) String clusterName,
                                               @RequestParam(required = false) String namespace,
                                               @RequestParam(required = false) String tenantId,
                                               @RequestParam(required = false) Long start,
                                               @RequestParam(required = false) Long end) {
        // 请求租户和登录身份分别传入，服务结合两者限定服务名的查询范围。
        return new ResponseData<>(traces.serviceNames(clusterName, namespace, start, end,
                tenantId, auth.hatTenantId()));
    }

    /**
     * 查看一条 trace 的完整调用链（span 列表按开始时间排序）。
     *
     * @return 统一响应，数据类型为 TraceDetailDTO
     */
    @GetMapping("/{traceId}")
    @Operation(summary = "查看一条 trace 的完整调用链（span 列表按开始时间排序）",
            description = "租户用户只返回其被分配命名空间内的 span")
    public ResponseData<TraceDetailDTO> get(@PathVariable String traceId) {
        return new ResponseData<>(traces.get(traceId, auth.hatTenantId()));
    }
}
