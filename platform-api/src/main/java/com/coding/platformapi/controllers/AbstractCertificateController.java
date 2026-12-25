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

    /**
     * 查询证书及签发配置。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 View
     */
    @Operation(summary = "查询证书及签发配置")
    @PostMapping
    public ResponseData<View> read(@RequestBody Query body) {
        return new ResponseData<>(service.read(platform, body));
    }

    /**
     * 查询证书的使用情况。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 Usage 列表
     */
    @Operation(summary = "查询证书的使用情况")
    @PostMapping("/usages")
    public ResponseData<List<Usage>> usages(@RequestBody UsageQuery body) {
        return new ResponseData<>(service.usages(platform, body));
    }

    /**
     * 签发证书。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 Status
     */
    @Operation(summary = "签发证书")
    @PostMapping("/issue")
    @Auditable(action = AuditAction.CERTIFICATE_ISSUE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Status> issue(@RequestBody Issue body) {
        return new ResponseData<>(service.issue(platform, body));
    }

    /**
     * 更新证书配置。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 Status
     */
    @Operation(summary = "更新证书配置")
    @PostMapping("/update")
    @Auditable(action = AuditAction.CERTIFICATE_UPDATE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Status> update(@RequestBody Issue body) {
        return new ResponseData<>(service.update(platform, body));
    }

    /**
     * 触发证书续期。
     *
     * @param body 请求体
     * @return 统一响应，数据类型为 Status
     */
    @Operation(summary = "触发证书续期")
    @PostMapping("/renew")
    @Auditable(action = AuditAction.CERTIFICATE_RENEW, target = "#body.name()", scope = SCOPE)
    public ResponseData<Status> renew(@RequestBody Action body) {
        return new ResponseData<>(service.renew(platform, body));
    }

    /**
     * 删除证书。
     *
     * @param body 请求体
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "删除证书")
    @PostMapping("/delete")
    @Auditable(action = AuditAction.CERTIFICATE_DELETE, target = "#body.name()", scope = SCOPE)
    public ResponseData<Void> delete(@RequestBody Action body) {
        service.delete(platform, body);
        return new ResponseData<>();
    }
}
