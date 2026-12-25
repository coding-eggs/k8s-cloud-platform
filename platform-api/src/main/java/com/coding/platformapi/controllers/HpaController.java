package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.HpaDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.HpaService;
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
 * 资源管理 - HPA。本层只做 HTTP 绑定与 {@link ResponseData} 包装。
 * autoscaling v1/v2 的版本分派在 k8s-server 侧按集群 capability 完成；「一负载一 HPA」硬校验在
 * {@link HpaService}（分层约定见 docs/development/backend-layering.md）。
 */
@Tag(name = "资源管理-HPA", description = "命名空间内 HorizontalPodAutoscaler（v1/v2 由 k8s-server 按集群能力分派）")
@RestController
@RequestMapping("/hpas")
@RequiredArgsConstructor
public class HpaController {

    private final HpaService hpaService;

    /**
     * 列出 HPA。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 HpaDTO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "列出 HPA")
    public ResponseData<List<HpaDTO>> list(@RequestBody HpaDTO body) {
        return new ResponseData<>(hpaService.list(body));
    }

    /**
     * 查询 HPA。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 统一响应，数据类型为 HpaDTO
     */
    @GetMapping("/{name}")
    @Operation(summary = "查询 HPA")
    public ResponseData<HpaDTO> get(@PathVariable String name,
                                    @RequestParam String tenantId,
                                    @RequestParam String clusterId,
                                    @RequestParam String namespace) {
        return new ResponseData<>(hpaService.get(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询 HPA YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 资源的 YAML 文本
     */
    @GetMapping("/{name}/yaml")
    @Operation(summary = "查询 HPA YAML（只读展示）")
    public ResponseData<String> yaml(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        return new ResponseData<>(hpaService.yaml(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建 HPA。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 HpaDTO
     */
    @PostMapping
    @Operation(summary = "创建 HPA")
    @Auditable(action = AuditAction.HPA_CREATE)
    public ResponseData<HpaDTO> create(@RequestBody HpaDTO body) {
        //scaleTargetRef 重复绑定（一负载一 HPA）由 HpaService 校验
        return new ResponseData<>(hpaService.create(body));
    }

    /**
     * 更新 HPA。
     *
     * @param name 目标名称
     * @param body 请求体
     * @return 统一响应，数据类型为 HpaDTO
     */
    @PutMapping("/{name}")
    @Operation(summary = "更新 HPA")
    @Auditable(action = AuditAction.HPA_UPDATE)
    public ResponseData<HpaDTO> update(@PathVariable String name, @RequestBody HpaDTO body) {
        body.setName(name);
        return new ResponseData<>(hpaService.update(body));
    }

    /**
     * 删除 HPA。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/{name}")
    @Operation(summary = "删除 HPA")
    @Auditable(action = AuditAction.HPA_DELETE)
    public ResponseData<Void> delete(@PathVariable String name,
                                     @RequestParam String tenantId,
                                     @RequestParam String clusterId,
                                     @RequestParam String namespace) {
        hpaService.delete(name, tenantId, clusterId, namespace);
        return new ResponseData<>();
    }

}
