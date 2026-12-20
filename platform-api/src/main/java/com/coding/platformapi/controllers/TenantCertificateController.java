package com.coding.platformapi.controllers;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.MountQuery;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Mountable;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.CertificateService;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

@RestController
@RequestMapping("/certificates")
public class TenantCertificateController extends AbstractCertificateController {
    public TenantCertificateController(CertificateService service) {
        super(service, false);
    }

    /** 工作负载编辑器共用的 Secret 挂载候选，权限与 Secret 列表保持一致。 */
    @PostMapping("/mount-options")
    public ResponseData<List<Mountable>> mountOptions(@RequestBody MountQuery body) {
        return new ResponseData<>(service.mountOptions(body));
    }
}
