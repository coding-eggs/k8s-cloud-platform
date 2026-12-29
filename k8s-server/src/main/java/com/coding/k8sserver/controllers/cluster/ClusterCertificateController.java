package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.controllers.base.AbstractCertificateController;
import com.coding.k8sserver.services.CertificateAccess;
import com.coding.k8sserver.services.CertificateManagement;
import com.coding.k8sserver.services.CertificateReferences;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.web.bind.annotation.*;

/** 集群证书的集群执行接口。 */
@Tag(name = "集群证书")
@RestController
@RequestMapping("/components/certificates")
public class ClusterCertificateController extends AbstractCertificateController {
    /**
     * 将共享的证书操作限定在平台管理入口，按集群访问权及平台管理员身份校验请求。
     *
     * @param access 核对集群访问范围和当前权限
     * @param management 执行证书的查询、签发、续期和删除
     * @param references 查询工作负载等资源对证书的引用
     */
    public ClusterCertificateController(CertificateAccess access, CertificateManagement management,
                                        CertificateReferences references) {
        super(access, management, references, AccessBoundary.PLATFORM);
    }

    /**
     * 创建证书签发机构。
     *
     * @param setup 配置参数
     * @return 统一响应，数据类型为 Issuer
     */
    @Operation(summary = "创建证书签发机构")
    @PostMapping("/issuer")
    public ResponseData<Issuer> createIssuer(@RequestBody IssuerSetup setup) {
        return new ResponseData<>(management.createIssuer(access.resolve(setup, false, true), setup));
    }

    /**
     * 设置命名空间证书策略。
     *
     * @param policy 策略配置
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "设置命名空间证书策略")
    @PostMapping("/policy")
    public ResponseData<Void> savePolicy(@RequestBody Policy policy) {
        management.savePolicy(access.resolve(policy, false, true), policy);
        return new ResponseData<>();
    }
}
