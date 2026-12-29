package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.MountQuery;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Mountable;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.CertificateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** 租户证书的管理面接口。 */
@Tag(name = "租户证书")
@RestController
@RequestMapping("/certificates")
public class TenantCertificateController extends AbstractCertificateController {
    /**
     * 将共享证书接口绑定到租户侧，由服务按租户范围处理请求。
     *
     * @param service 处理租户侧证书查询、签发和维护的服务
     */
    public TenantCertificateController(CertificateService service) {
        super(service, false);
    }

    /** 工作负载编辑器共用的 Secret 挂载候选，权限与 Secret 列表保持一致。 */
    @Operation(summary = "列出可挂载的证书")
    @PostMapping("/mount-options")
    public ResponseData<List<Mountable>> mountOptions(@RequestBody MountQuery body) {
        return new ResponseData<>(service.mountOptions(body));
    }
}
