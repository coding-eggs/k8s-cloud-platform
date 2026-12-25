package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.PrometheusRuleService;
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
 * 资源管理 - PrometheusRule（CRD，集群未装 Prometheus Operator 时透传 404）。
 * <p>本层只做 HTTP 绑定与 {@link ResponseData} 包装；内容校验与 {@code labels.namespace} 代打在
 * {@link PrometheusRuleService}（分层约定见 docs/development/backend-layering.md）。
 */
@Tag(name = "资源管理-PrometheusRule", description = "命名空间内 PrometheusRule")
@RestController
@RequestMapping("/prometheusrules")
@RequiredArgsConstructor
public class PrometheusRuleController {

    private final PrometheusRuleService ruleService;

    /**
     * 列出 PrometheusRule。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 PrometheusRuleDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出 PrometheusRule")
    public ResponseData<List<PrometheusRuleDTO>> list(@RequestBody PrometheusRuleDTO body) {
        return new ResponseData<>(ruleService.list(body));
    }

    /**
     * 查询 PrometheusRule。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 PrometheusRuleDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询 PrometheusRule")
    public ResponseData<PrometheusRuleDTO> get(@PathVariable String name,
                                               @RequestParam String tenantId,
                                               @RequestParam String clusterId,
                                               @RequestParam String namespace) {
        return new ResponseData<>(ruleService.get(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 PrometheusRule YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询 PrometheusRule YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        return new ResponseData<>(ruleService.yaml(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建 PrometheusRule。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 PrometheusRuleDTO
     */
    @PostMapping
    @Operation(summary = "创建 PrometheusRule")
    @Auditable(action = AuditAction.PROMETHEUSRULE_CREATE)
    public ResponseData<PrometheusRuleDTO> create(@RequestBody PrometheusRuleDTO body) {
        return new ResponseData<>(ruleService.create(body));
    }

    /**
     * 更新 PrometheusRule。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 PrometheusRuleDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新 PrometheusRule")
    @Auditable(action = AuditAction.PROMETHEUSRULE_UPDATE)
    public ResponseData<PrometheusRuleDTO> update(@PathVariable String name, @RequestBody PrometheusRuleDTO body) {
        body.setName(name);
        return new ResponseData<>(ruleService.update(body));
    }

    /**
     * 删除 PrometheusRule。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除 PrometheusRule")
    @Auditable(action = AuditAction.PROMETHEUSRULE_DELETE)
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        ruleService.delete(name, tenantId, clusterId, namespace);
        return new ResponseData<>();
    }

}
