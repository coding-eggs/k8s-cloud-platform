package com.coding.platformapi.controllers;

import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.models.RegistryBrowseRequest;
import com.coding.platformapi.models.RegistryConnectionView;
import com.coding.platformapi.models.RegistrySuggestRequest;
import com.coding.platformapi.models.RegistrySuggestResponse;
import com.coding.platformapi.models.RegistryWarehouseView;
import com.coding.platformapi.registry.BrowseResult;
import com.coding.common.security.AuthContext;
import com.coding.platformapi.services.RegistryService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 镜像仓库的四个只读入口（租户可达）。本层只做 HTTP 绑定与 {@link ResponseData} 包装；
 * 业务与两条硬边界在 {@link RegistryService}（分层约定见 docs/development/backend-layering.md）。
 *
 * <p>权限行见 V2026_10_14_1 与 V2026_10_29_2：四个端点**共用** {@code tenant:registry:catalog}
 * （它们是同一件事「看镜像目录」的四个入口，都只读、都归同一页面同一批人）。
 * **四个都必须有行**，否则启动期交叉校验拒启。
 *
 * <p><b>审计：三个都不标</b> —— 补全是每按键一次的高频只读动作，逐次写审计等于淹掉审计表；
 * 浏览同理。见 spec §8（有意不做，勿当缺口）。这条由 {@code RegistryControllerTest} 钉着。
 */
@Tag(name = "镜像仓库", description = "镜像候选值补全与只读目录浏览（Harbor）")
@RestController
@RequestMapping("/registry")
@RequiredArgsConstructor
public class RegistryController {

    private final RegistryService registryService;

    /** 租户帽：把「别人家的 Harbor 凭据」过滤掉（管理员 base token 为 null = 全量） */
    private final AuthContext auth;

    /**
     * 镜像候选值。
     *
     * @param request 请求参数
     * @return 镜像候选值
     */
    @Operation(summary = "镜像候选值",
            description = "入参是输入框里的整串。返回**要填进去的完整字符串**，前端整段替换。"
                    + "匹配不到已配连接时返回空且不发请求；对端失败静默降级为空，不弹错")
    @PostMapping("/suggest")
    public ResponseData<RegistrySuggestResponse> suggest(@RequestBody RegistrySuggestRequest request) {
        // 按当前租户身份筛选候选来源，再用镜像前缀查询建议。
        return new ResponseData<>(registryService.suggest(request.getImagePrefix(), auth.hatTenantId()));
    }

    /**
     * 浏览一层。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 BrowseResult
     */
    @Operation(summary = "浏览一层",
            description = "path 为空 = 第一层。面包屑与层级深度由方言决定，前端不认识层级名。"
                    + "失败**会报错**（与 suggest 姿态不同）")
    @PostMapping("/browse")
    public ResponseData<BrowseResult> browse(@RequestBody RegistryBrowseRequest request) {
        // 浏览条件来自请求，可用连接范围仍由调用者的租户身份限定。
        return new ResponseData<>(registryService.browse(request, auth.hatTenantId()));
    }

    /**
     * 可浏览的连接。
     *
     * @return 封装在统一响应中的 RegistryConnectionView 列表
     */
    @Operation(summary = "可浏览的连接",
            description = "窄投影：只回 id/name/type/endpoint，只列启用的镜像仓库类连接。"
                    + "不复用 /credential/list —— 那个要平台管理员的码，租户进页面就会 403")
    @PostMapping("/connections")
    public ResponseData<List<RegistryConnectionView>> connections() {
        // 连接清单只传入登录上下文中的租户，调用方不能另选租户。
        return new ResponseData<>(registryService.connections(auth.hatTenantId()));
    }

    /**
     * 仓库清单。
     *
     * @return 封装在统一响应中的 RegistryWarehouseView 列表
     */
    @Operation(summary = "仓库清单",
            description = "按 host 聚合的只读视图：安装记录 ∪ 凭据行 ∪ 内置 Docker Hub。"
                    + "租户只看得到自己可见的那些（与 /registry/connections 同一套可见性规则）")
    @PostMapping("/warehouses")
    public ResponseData<List<RegistryWarehouseView>> warehouses() {
        // 用登录身份中的租户限定可浏览的仓库来源。
        return new ResponseData<>(registryService.warehouses(auth.hatTenantId()));
    }
}
