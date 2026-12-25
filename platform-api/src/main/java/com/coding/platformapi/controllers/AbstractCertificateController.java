package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.CertificateService;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;

import java.util.List;

/** 入口由具体控制器固定，客户端不能通过请求参数切换平台与租户身份。 */
@RequiredArgsConstructor
public abstract class AbstractCertificateController {
    protected static final String SCOPE = "null,#body.clusterId(),#body.namespace()";

    protected final CertificateService service;
    private final boolean platform;

    @Operation(summary = "查询证书及签发配置")
    @PostMapping
    public ResponseData<View> read(@RequestBody Query body) {
        return new ResponseData<>(service.read(platform, body));
    }

    @Operation(summary = "查询证书的使用情况")
    @PostMapping("/usages")
    public ResponseData<List<Usage>> usages(@RequestBody UsageQuery body) {
        return new ResponseData<>(service.usages(platform, body));
    }

    @Operation(summary = "签发证书")
    @PostMapping("/issue")
    @Auditable(action = AuditAction.CERTIFICATE_ISSUE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Status> issue(@RequestBody Issue body) {
        return new ResponseData<>(service.issue(platform, body));
    }

    @Operation(summary = "更新证书配置")
    @PostMapping("/update")
    @Auditable(action = AuditAction.CERTIFICATE_UPDATE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Status> update(@RequestBody Issue body) {
        return new ResponseData<>(service.update(platform, body));
    }

    @Operation(summary = "触发证书续期")
    @PostMapping("/renew")
    @Auditable(action = AuditAction.CERTIFICATE_RENEW, target = "#body.name()", scope = SCOPE)
    public ResponseData<Status> renew(@RequestBody Action body) {
        return new ResponseData<>(service.renew(platform, body));
    }

    @Operation(summary = "删除证书")
    @PostMapping("/delete")
    @Auditable(action = AuditAction.CERTIFICATE_DELETE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Void> delete(@RequestBody Action body) {
        service.delete(platform, body);
        return new ResponseData<>();
    }
}
