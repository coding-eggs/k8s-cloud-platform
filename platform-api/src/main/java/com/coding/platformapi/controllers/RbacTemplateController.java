package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.models.RbacTemplateVO;
import com.coding.platformapi.models.TemplateCreateRequest;
import com.coding.platformapi.models.TemplateKeyRequest;
import com.coding.platformapi.models.TemplateUpdateRequest;
import com.coding.platformapi.services.RbacTemplateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** RBAC 模板管理的管理面接口。 */
@Tag(name = "RBAC 模板管理")
@RestController
@RequestMapping("/rbacTemplate")
public class RbacTemplateController {

    @Autowired
    private RbacTemplateService templateService;

    /**
     * 创建模板。
     *
     * @param request 创建 RBAC 模板请求
     * @return RBAC 模板视图（rules 已解析为结构化规则）
     */
    @PostMapping("/create")
    @Operation(summary = "创建模板", description = "校验命名与规则后入库，并同步 ClusterRole（tn-tpl-<name>）到各启用集群")
    @Auditable(action = AuditAction.RBAC_TEMPLATE_CREATE, target = "#request.name")
    public ResponseData<RbacTemplateVO> create(@RequestBody TemplateCreateRequest request) {
        return new ResponseData<>(templateService.create(request));
    }

    /**
     * 模板列表。
     *
     * @return 封装在统一响应中的 RbacTemplateVO 列表
     */
    @PostMapping("/list")
    @Operation(summary = "模板列表", description = "rules 已解析为结构化规则")
    public ResponseData<List<RbacTemplateVO>> list() {
        return new ResponseData<>(templateService.list());
    }

    /**
     * 模板详情。
     *
     * @param request RBAC 模板 id 请求
     * @return RBAC 模板视图（rules 已解析为结构化规则）
     */
    @PostMapping("/get")
    @Operation(summary = "模板详情")
    public ResponseData<RbacTemplateVO> get(@RequestBody TemplateKeyRequest request) {
        return new ResponseData<>(templateService.get(request));
    }

    /**
     * 更新模板。
     *
     * @param request 更新 RBAC 模板请求（内置模板不可修改；名称创建后不可改）
     * @return RBAC 模板视图（rules 已解析为结构化规则）
     */
    @PostMapping("/update")
    @Operation(summary = "更新模板", description = "描述/规则；内置模板不可改；规则变更即时同步各集群 ClusterRole")
    @Auditable(action = AuditAction.RBAC_TEMPLATE_UPDATE, target = "#request.id")
    public ResponseData<RbacTemplateVO> update(@RequestBody TemplateUpdateRequest request) {
        return new ResponseData<>(templateService.update(request));
    }

    /**
     * 删除模板。
     *
     * @param request RBAC 模板 id 请求
     * @return 操作状态，不携带业务数据
     */
    @PostMapping("/delete")
    @Operation(summary = "删除模板", description = "内置保护 + 被分配引用时禁删；软删后清理各集群 ClusterRole")
    @Auditable(action = AuditAction.RBAC_TEMPLATE_DELETE, target = "#request.id")
    public ResponseData<Void> delete(@RequestBody TemplateKeyRequest request) {
        templateService.delete(request);
        return new ResponseData<>();
    }

    /**
     * 重下发全部模板到所有集群。
     *
     * @return 统一响应，数据类型为 Integer
     */
    @PostMapping("/sync-all")
    @Operation(summary = "重下发全部模板到所有集群",
            description = "把数据库中的模板同步到所有启用集群的 tn-tpl-* ClusterRole。全部成功时返回模板数，有失败时列出对应模板和集群。")
    @Auditable(action = AuditAction.RBAC_TEMPLATE_SYNC_ALL)
    public ResponseData<Integer> syncAll() {
        return new ResponseData<>(templateService.syncAll());
    }
}
