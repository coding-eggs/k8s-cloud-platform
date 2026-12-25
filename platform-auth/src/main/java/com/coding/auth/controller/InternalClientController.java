package com.coding.auth.controller;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.auth.client.ClientAdminRequest;
import com.coding.auth.client.ClientAdminView;
import com.coding.auth.client.ClientCreated;
import com.coding.auth.client.ClientSecrets;
import com.coding.auth.client.OAuth2Scope;
import com.coding.auth.service.ClientAdminService;
import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.system.ResponseData;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 客户端管理的内部接口，挂在平台网关后面：浏览器 {@code /api/oauth-clients/**} → 网关 → 这里（网关 spec §7）。
 * 网关和 Auth 均按 platform-auth 的接口权限行校验（见 {@code InternalApiSecurityConfig}）。
 * 写操作审计在这里记（action / target 与原 api 转发层一致）。规则与读写都在 auth，
 * 因为对称密钥要用 auth 自己的加密密钥落库，私钥不出 auth（spec §4.6）。
 */
@Tag(name = "OAuth2 客户端管理")
@RestController
@RequestMapping("/internal/clients")
@RequiredArgsConstructor
public class InternalClientController {

    private final ClientAdminService clientAdminService;

    /**
     * id 是注册记录的内部主键，与 OAuth2 请求中的 client_id 分开使用。
     *
     * @param id 客户端注册记录的内部主键
     */
    @Schema(description = "按内部注册主键定位 OAuth 客户端的请求")
    public record IdRequest(
            @Schema(description = "客户端注册记录的内部主键") String id) {
    }

    /**
     * 指定待变更客户端和目标启用状态。
     *
     * @param id 客户端注册记录的内部主键
     * @param enabled 是否启用客户端
     */
    @Schema(description = "OAuth 客户端启用或停用请求")
    public record EnableRequest(
            @Schema(description = "客户端注册记录的内部主键") String id,
            @Schema(description = "是否启用客户端") boolean enabled) {
    }

    /**
     * which 指定本次重置的密钥，client 用于客户端认证，jws 用于签名，jwe 用于加密。
     *
     * @param id 客户端注册记录的内部主键
     * @param which 需要重置的密钥类别
     */
    @Schema(description = "按密钥类别重置客户端密钥的请求")
    public record ResetSecretRequest(
            @Schema(description = "客户端注册记录的内部主键") String id,
            @Schema(description = "需要重置的密钥类别") String which) {
    }

    /**
     * 列出 OAuth2 客户端。
     *
     * @return 封装在统一响应中的 ClientAdminView 列表
     */
    @Operation(summary = "列出 OAuth2 客户端")
    @PostMapping("/list")
    public ResponseData<List<ClientAdminView>> list() {
        return new ResponseData<>(clientAdminService.list());
    }

    /**
     * 查询 OAuth2 客户端详情。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ClientAdminView
     */
    @Operation(summary = "查询 OAuth2 客户端详情")
    @PostMapping("/get")
    public ResponseData<ClientAdminView> get(@RequestBody IdRequest request) {
        return new ResponseData<>(clientAdminService.get(request.id()));
    }

    /**
     * 列出客户端可选的授权范围。
     *
     * @return 封装在统一响应中的 OAuth2Scope 列表
     */
    @Operation(summary = "列出客户端可选的授权范围")
    @PostMapping("/scopes")
    public ResponseData<List<OAuth2Scope>> scopes() {
        return new ResponseData<>(clientAdminService.scopes());
    }

    /**
     * 创建 OAuth2 客户端。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ClientCreated
     */
    @Operation(summary = "创建 OAuth2 客户端")
    @PostMapping("/create")
    @Auditable(action = AuditAction.OAUTH_CLIENT_CREATE, target = "#request.clientId")
    public ResponseData<ClientCreated> create(@RequestBody ClientAdminRequest request) {
        return new ResponseData<>(clientAdminService.create(request));
    }

    /**
     * 更新 OAuth2 客户端配置。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ClientCreated
     */
    @Operation(summary = "更新 OAuth2 客户端配置")
    @PostMapping("/update")
    @Auditable(action = AuditAction.OAUTH_CLIENT_UPDATE, target = "#request.id")
    public ResponseData<ClientCreated> update(@RequestBody ClientAdminRequest request) {
        return new ResponseData<>(clientAdminService.update(request));
    }

    /**
     * 删除 OAuth2 客户端。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "删除 OAuth2 客户端")
    @PostMapping("/delete")
    @Auditable(action = AuditAction.OAUTH_CLIENT_DELETE, target = "#request.id")
    public ResponseData<Void> delete(@RequestBody IdRequest request) {
        clientAdminService.delete(request.id());
        return new ResponseData<>();
    }

    /**
     * 启用或停用 OAuth2 客户端。
     *
     * @param request 请求参数
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "启用或停用 OAuth2 客户端")
    @PostMapping("/enable")
    @Auditable(action = AuditAction.OAUTH_CLIENT_ENABLE, target = "#request.id")
    public ResponseData<Void> enable(@RequestBody EnableRequest request) {
        clientAdminService.setEnabled(request.id(), request.enabled());
        return new ResponseData<>();
    }

    /**
     * 重置指定的客户端密钥。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ClientSecrets
     */
    @Operation(summary = "重置指定的客户端密钥")
    @PostMapping("/reset-secret")
    @Auditable(action = AuditAction.OAUTH_CLIENT_RESET_SECRET, target = "#request.id")
    public ResponseData<ClientSecrets> resetSecret(@RequestBody ResetSecretRequest request) {
        return new ResponseData<>(clientAdminService.resetSecret(request.id(), request.which()));
    }
}
