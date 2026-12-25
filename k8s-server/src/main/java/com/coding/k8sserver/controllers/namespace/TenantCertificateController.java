package com.coding.k8sserver.controllers.namespace;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Mountable;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.MountQuery;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.controllers.base.AbstractCertificateController;
import com.coding.k8sserver.services.CertificateAccess;
import com.coding.k8sserver.services.CertificateManagement;
import com.coding.k8sserver.services.CertificateReferences;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.*;

/** 租户证书的集群执行接口。 */
@Tag(name = "租户证书")
@RestController
@RequestMapping("/certificates")
public class TenantCertificateController extends AbstractCertificateController {
    public TenantCertificateController(CertificateAccess access, CertificateManagement management,
                                        CertificateReferences references) {
        super(access, management, references, AccessBoundary.TENANT);
    }

    /**
     * 列出可挂载的证书。
     *
     * @param request 请求参数
     * @return 封装在统一响应中的 Mountable 列表
     */
    @Operation(summary = "列出可挂载的证书")
    @PostMapping("/mount-options")
    public ResponseData<List<Mountable>> mountOptions(@RequestBody MountQuery request) {
        CertificateAccess.Scope s = access.mounts(request);
        return new ResponseData<>(references.options(s, access.reader(s)));
    }
}
