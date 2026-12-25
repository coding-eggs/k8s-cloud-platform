package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.TlsRouteDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.TlsRouteService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 资源管理 - TLSRoute（gateway.networking.k8s.io CRD，租户域，集群未装 Gateway API 时透传 404）。
 * <p>本层只做 HTTP 绑定与 {@link ResponseData} 包装；业务规则在 {@link TlsRouteService}。
 * <p>L4 路由没有七层匹配也没有 filter，建模核心集就是 parentRefs + rules{name, backendRefs}；
 * spec 级未建模键（如 v1.6 的 {@code useDefaultGateways}）的保全在 k8s-core 的 fetch-overlay 里，与本层无关。
 * <p><b>CRD 版本不固定</b>：v1.6 起 GA 于 {@code v1}，更早的集群只有 {@code v1alpha2} ——
 * 由后端按集群 capability 分派（{@code resolveL4Version}），前端与本层都不感知。
 */
@Tag(name = "资源管理-TLSRoute", description = "命名空间内 TLSRoute（租户域）")
@RestController
@RequestMapping("/tlsroutes")
@RequiredArgsConstructor
public class TlsRouteController {

    private final TlsRouteService tlsRouteService;

    /**
     * 列出 TLSRoute。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 TlsRouteDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出 TLSRoute")
    public ResponseData<List<TlsRouteDTO>> list(@RequestBody TlsRouteDTO body) {
        return new ResponseData<>(tlsRouteService.list(body));
    }

    /**
     * 查询 TLSRoute。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 TlsRouteDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询 TLSRoute")
    public ResponseData<TlsRouteDTO> get(@PathVariable String name,
                                          @RequestParam String tenantId,
                                          @RequestParam String clusterId,
                                          @RequestParam String namespace) {
        return new ResponseData<>(tlsRouteService.get(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 TLSRoute YAML（只读全保真）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询 TLSRoute YAML（只读全保真）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        return new ResponseData<>(tlsRouteService.yaml(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建 TLSRoute。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 TlsRouteDTO
     */
    @PostMapping
    @Operation(summary = "创建 TLSRoute")
    @Auditable(action = AuditAction.TLSROUTE_CREATE)
    public ResponseData<TlsRouteDTO> create(@RequestBody TlsRouteDTO body) {
        return new ResponseData<>(tlsRouteService.create(body));
    }

    /**
     * 更新 TLSRoute。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 TlsRouteDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新 TLSRoute")
    @Auditable(action = AuditAction.TLSROUTE_UPDATE)
    public ResponseData<TlsRouteDTO> update(@PathVariable String name, @RequestBody TlsRouteDTO body) {
        body.setName(name);
        return new ResponseData<>(tlsRouteService.update(body));
    }

    /**
     * 删除 TLSRoute。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除 TLSRoute")
    @Auditable(action = AuditAction.TLSROUTE_DELETE)
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        tlsRouteService.delete(name, tenantId, clusterId, namespace);
        return new ResponseData<>();
    }

}
