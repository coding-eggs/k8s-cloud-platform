package com.coding.k8sserver.controllers.middleware;

import com.coding.common.models.middleware.EsIndexDetailDTO;
import com.coding.common.models.middleware.EsIndexSummaryDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareIndexRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareExposeRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewarePasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import com.coding.common.models.middleware.MiddlewareUserCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserCredentialDTO;
import com.coding.common.models.middleware.MiddlewareUserDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserListRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserPasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareUserView;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.middleware.MiddlewareExposeService;
import com.coding.k8sserver.middleware.MiddlewareInstanceService;
import com.coding.k8sserver.middleware.MiddlewareUserService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 中间件实例（**TENANT 边界**）：租户与管理员共用，身份与分配表校验在
 * {@code ResourceAccessResolver}（见 {@link MiddlewareInstanceService}）。
 */
@Tag(name = "中间件-实例", description = "创建/扩容/删除/状态")
@RestController
@RequestMapping("/middleware")
public class MiddlewareInstanceController implements AccessBoundaryAware {

    private final MiddlewareInstanceService service;
    private final MiddlewareUserService users;
    private final MiddlewareExposeService expose;

    public MiddlewareInstanceController(MiddlewareInstanceService service, MiddlewareUserService users,
                                        MiddlewareExposeService expose) {
        this.service = service;
        this.users = users;
        this.expose = expose;
    }

    /**
     * 下发中间件端点的对外暴露对象（网关路由 / NodePort Service / 全删）。
     *
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/expose/apply")
    @Operation(summary = "下发中间件端点的对外暴露对象（网关路由 / NodePort Service / 全删）")
    public ResponseData<Boolean> exposeApply(
            @RequestBody MiddlewareExposeRequestDTO request) {
        expose.apply(request);
        return new ResponseData<>(true);
    }

    /**
     * 删除某实例的全部对外暴露对象（按标签）。
     *
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/expose/delete-all")
    @Operation(summary = "删除某实例的全部对外暴露对象（按标签）")
    public ResponseData<Boolean> exposeDeleteAll(
            @RequestBody MiddlewareExposeRequestDTO request) {
        expose.deleteAll(request);
        return new ResponseData<>(true);
    }

    /** 声明本控制器采用 TENANT 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.TENANT;
    }

    /**
     * 创建实例（写凭据 Secret + 建 CR）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/{code}/instances")
    @Operation(summary = "创建实例（写凭据 Secret + 建 CR）")
    public ResponseData<Boolean> create(@PathVariable("code") String code,
                                        @RequestBody MiddlewareCreateRequestDTO request) {
        request.setCode(code);
        service.create(request);
        return new ResponseData<>(true);
    }

    /**
     * 扩容（节点数/资源）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/{code}/instances/scale")
    @Operation(summary = "扩容（节点数/资源）")
    public ResponseData<Boolean> scale(@PathVariable("code") String code,
                                       @RequestBody MiddlewareScaleRequestDTO request) {
        request.setCode(code);
        service.scale(request);
        return new ResponseData<>(true);
    }

    /**
     * 删除实例（keepPvc=false 时连同 PVC 一起删）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/{code}/instances/delete")
    @Operation(summary = "删除实例（keepPvc=false 时连同 PVC 一起删）")
    public ResponseData<Boolean> delete(@PathVariable("code") String code,
                                        @RequestBody MiddlewareDeleteRequestDTO request) {
        request.setCode(code);
        service.delete(request);
        return new ResponseData<>(true);
    }

    /**
     * 改实例的鉴权口令（Milvus）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/{code}/instances/password")
    @Operation(summary = "改实例的鉴权口令（Milvus）",
            description = "旧口令由 k8s-server 从鉴权 Secret 读；先调 Milvus 的 update_password，成功后写回 Secret")
    public ResponseData<Boolean> changePassword(@PathVariable("code") String code,
                                                @RequestBody MiddlewarePasswordRequestDTO request) {
        request.setCode(code);
        service.changePassword(request);
        return new ResponseData<>(true);
    }

    /**
     * 实例的账号列表（平台建的内置账号 + 平台建的普通账号）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 封装在统一响应中的 MiddlewareUserView 列表
     */
    @PostMapping("/{code}/instances/users")
    @Operation(summary = "实例的账号列表（平台建的内置账号 + 平台建的普通账号）")
    public ResponseData<List<MiddlewareUserView>> listUsers(@PathVariable("code") String code,
                                                            @RequestBody MiddlewareUserListRequestDTO request) {
        return new ResponseData<>(users.list(code, request));
    }

    /**
     * 该实例可选的账号角色（有的实例是现查的，如 Milvus）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 封装在统一响应中的 String 列表
     */
    @PostMapping("/{code}/instances/users/roles")
    @Operation(summary = "该实例可选的账号角色（有的实例是现查的，如 Milvus）")
    public ResponseData<List<String>> userRoles(@PathVariable("code") String code,
                                                @RequestBody MiddlewareUserListRequestDTO request) {
        return new ResponseData<>(users.roles(code, request));
    }

    /**
     * 新增实例账号（返回一次性明文口令）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 统一响应，数据类型为 MiddlewareUserCredentialDTO
     */
    @PostMapping("/{code}/instances/users/create")
    @Operation(summary = "新增实例账号（返回一次性明文口令）")
    public ResponseData<MiddlewareUserCredentialDTO> createUser(@PathVariable("code") String code,
                                                                @RequestBody MiddlewareUserCreateRequestDTO request) {
        return new ResponseData<>(users.create(code, request));
    }

    /**
     * 改实例账号口令（返回一次性明文口令）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 统一响应，数据类型为 MiddlewareUserCredentialDTO
     */
    @PostMapping("/{code}/instances/users/password")
    @Operation(summary = "改实例账号口令（返回一次性明文口令）")
    public ResponseData<MiddlewareUserCredentialDTO> changeUserPassword(
            @PathVariable("code") String code, @RequestBody MiddlewareUserPasswordRequestDTO request) {
        return new ResponseData<>(users.changePassword(code, request));
    }

    /**
     * 删除实例账号（内置账号拒绝）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/{code}/instances/users/delete")
    @Operation(summary = "删除实例账号（内置账号拒绝）")
    public ResponseData<Boolean> deleteUser(@PathVariable("code") String code,
                                            @RequestBody MiddlewareUserDeleteRequestDTO request) {
        users.drop(code, request);
        return new ResponseData<>(true);
    }

    /**
     * 实例实时对象（CR + YAML + Pod/PVC/Service，详情页用）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 统一响应，数据类型为 MiddlewareInstanceLiveDTO
     */
    @PostMapping("/{code}/detail")
    @Operation(summary = "实例实时对象（CR + YAML + Pod/PVC/Service，详情页用）")
    public ResponseData<MiddlewareInstanceLiveDTO> detail(@PathVariable("code") String code,
                                                          @RequestBody MiddlewareDetailRequestDTO request) {
        request.setCode(code);
        return new ResponseData<>(service.detail(request));
    }

    /**
     * 批量读实例实时状态。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 封装在统一响应中的 MiddlewareStatusResultDTO 列表
     */
    @PostMapping("/{code}/status")
    @Operation(summary = "批量读实例实时状态")
    public ResponseData<List<MiddlewareStatusResultDTO>> status(@PathVariable("code") String code,
                                                                @RequestBody MiddlewareStatusRequestDTO request) {
        request.setCode(code);
        return new ResponseData<>(service.status(request));
    }

    /**
     * 实例的索引列表（Elasticsearch，只读）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 封装在统一响应中的 EsIndexSummaryDTO 列表
     */
    @PostMapping("/{code}/instances/indexes")
    @Operation(summary = "实例的索引列表（Elasticsearch，只读）",
            description = "索引不是 K8s 对象，直接问 ES 自己（_cat/indices）；应用层已按访问边界校验")
    public ResponseData<List<EsIndexSummaryDTO>> indices(@PathVariable("code") String code,
                                                         @RequestBody MiddlewareIndexRequestDTO request) {
        request.setCode(code);
        return new ResponseData<>(service.indices(request));
    }

    /**
     * 单个索引的 mapping / settings / aliases（Elasticsearch，只读）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 统一响应，数据类型为 EsIndexDetailDTO
     */
    @PostMapping("/{code}/instances/index")
    @Operation(summary = "单个索引的 mapping / settings / aliases（Elasticsearch，只读）",
            description = "aliases 里带各自的 filter —— 「这个别名看得见哪些文档」就在这里")
    public ResponseData<EsIndexDetailDTO> index(@PathVariable("code") String code,
                                                @RequestBody MiddlewareIndexRequestDTO request) {
        request.setCode(code);
        return new ResponseData<>(service.indexDetail(request));
    }

    /**
     * 删除一个索引（Elasticsearch，数据不可恢复）。
     *
     * @param code 中间件类型编码
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @PostMapping("/{code}/instances/index/delete")
    @Operation(summary = "删除一个索引（Elasticsearch，数据不可恢复）",
            description = "只接受完整索引名；通配符 / 逗号列表 / _all 直接拒。应用层已按访问边界与权限校验")
    public ResponseData<Boolean> deleteIndex(@PathVariable("code") String code,
                                             @RequestBody MiddlewareIndexRequestDTO request) {
        request.setCode(code);
        service.deleteIndex(request);
        return new ResponseData<>(true);
    }
}
