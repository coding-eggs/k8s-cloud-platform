package com.coding.k8sserver.controllers.chart;

import com.coding.common.models.k8s.dto.ChartApplyRequestDTO;
import com.coding.common.models.k8s.dto.ChartApplyResultDTO;
import com.coding.common.models.k8s.dto.ChartInspectRequestDTO;
import com.coding.common.models.k8s.dto.ChartInspectResultDTO;
import com.coding.common.models.k8s.dto.ChartPreviewRequestDTO;
import com.coding.common.models.k8s.dto.ChartPreviewResultDTO;
import com.coding.common.models.k8s.dto.ChartUninstallRequestDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.chart.ChartInstallService;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.components.ResourceAccessResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 应用商店执行链（**PLATFORM 边界**）。授权在 platform-api（tenant:app:install / platform:app:manage），
 * 本层只声明边界并执行。
 */
@Tag(name = "应用商店-执行", description = "chart 渲染/预览/安装/卸载（helm）")
@RestController
@RequestMapping("/chart")
public class ChartInstallController implements AccessBoundaryAware {

    private final ChartInstallService service;
    private final ResourceAccessResolver accessResolver;

    public ChartInstallController(ChartInstallService service, ResourceAccessResolver accessResolver) {
        this.service = service;
        this.accessResolver = accessResolver;
    }

    /** 声明本控制器采用 PLATFORM 访问边界，供端点授权检查使用。 */
    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.PLATFORM;
    }

    /**
     * 读取 Helm Chart 元数据和配置。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ChartInspectResultDTO
     */
    @Operation(summary = "读取 Helm Chart 元数据和配置")
    @PostMapping("/inspect")
    public ResponseData<ChartInspectResultDTO> inspect(@RequestBody ChartInspectRequestDTO request) {
        return new ResponseData<>(service.inspect(request));
    }

    /**
     * 预览 Helm Chart 部署内容。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ChartPreviewResultDTO
     */
    @Operation(summary = "预览 Helm Chart 部署内容")
    @PostMapping("/preview")
    public ResponseData<ChartPreviewResultDTO> preview(@RequestBody ChartPreviewRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.preview(request));
    }

    /**
     * 执行 Helm Chart 部署。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 ChartApplyResultDTO
     */
    @Operation(summary = "执行 Helm Chart 部署")
    @PostMapping("/apply")
    public ResponseData<ChartApplyResultDTO> apply(@RequestBody ChartApplyRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.apply(request));
    }

    /**
     * 卸载 Helm Release。
     *
     * @param request 请求参数
     * @return 布尔值及接口响应状态
     */
    @Operation(summary = "卸载 Helm Release")
    @PostMapping("/uninstall")
    public ResponseData<Boolean> uninstall(@RequestBody ChartUninstallRequestDTO request) {
        accessResolver.assertClusterAccess(request.getClusterId());
        return new ResponseData<>(service.uninstall(request));
    }
}
