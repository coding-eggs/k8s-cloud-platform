package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.CertificateService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

/** 集群证书的管理面接口。 */
@Tag(name = "集群证书")
@RestController
@RequestMapping("/cluster/certificates")
public class ClusterCertificateController extends AbstractCertificateController {
    public ClusterCertificateController(CertificateService service) {
        super(service, true);
    }

    /**
     * 创建证书签发机构。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 Issuer
     */
    @Operation(summary = "创建证书签发机构")
    @PostMapping("/issuer")
    @Auditable(action = AuditAction.CERTIFICATE_ISSUER_CREATE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Issuer> issuer(@RequestBody IssuerSetup body) {
        return new ResponseData<>(service.createIssuer(body));
    }

    /**
     * 设置命名空间证书策略。
     *
     * @param body 请求体
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "设置命名空间证书策略")
    @PostMapping("/policy")
    @Auditable(action = AuditAction.CERTIFICATE_POLICY_SET, target = "#body.namespace()", scope = SCOPE)
    public ResponseData<Void> policy(@RequestBody Policy body) {
        service.setPolicy(body);
        return new ResponseData<>();
    }
}
