package com.coding.k8sserver.controllers.base;

import com.coding.common.models.k8s.dto.ManagedTlsCertificate.*;
import com.coding.common.models.system.ResponseData;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import com.coding.k8sserver.services.CertificateAccess;
import com.coding.k8sserver.services.CertificateManagement;
import com.coding.k8sserver.services.CertificateReferences;
import io.swagger.v3.oas.annotations.Operation;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

/** 复用证书读取、签发、续期和删除入口，由具体控制器限定访问范围。 */
@RequiredArgsConstructor
public abstract class AbstractCertificateController implements AccessBoundaryAware {
    protected final CertificateAccess access;
    protected final CertificateManagement management;
    protected final CertificateReferences references;
    private final AccessBoundary boundary;

    /** 返回具体证书控制器在构造时指定的访问边界。 */
    @Override public AccessBoundary accessBoundary() { return boundary; }

    private CertificateAccess.Scope scope(Scoped query, boolean write) {
        return access.resolve(query, boundary == AccessBoundary.TENANT, write);
    }

    /**
     * 查询证书及签发配置。
     *
     * @param query 查询条件
     * @return 统一响应，数据类型为 View
     */
    @Operation(summary = "查询证书及签发配置")
    @PostMapping
    public ResponseData<View> read(@RequestBody Query query) {
        // 根据具体控制器的访问边界核对读取权限，租户视图还要按授权筛选证书和签发者。
        return new ResponseData<>(management.read(scope(query, false)));
    }

    /**
     * 查询证书的使用情况。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 Usage 列表
     */
    @Operation(summary = "查询证书的使用情况")
    @PostMapping("/usages")
    public ResponseData<List<Usage>> usages(@RequestBody UsageQuery query) {
        CertificateAccess.Scope s = scope(query, false);
        // 凭据和工作负载的引用查询使用当前范围的读取客户端，租户请求沿用租户服务账号。
        return new ResponseData<>(references.usages(s, access.reader(s), query.name()));
    }

    /**
     * 签发证书。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 Status
     */
    @Operation(summary = "签发证书")
    @PostMapping("/issue")
    public ResponseData<Status> issue(@RequestBody Issue request) {
        // 先核对管理权限，再按新签发流程检查证书名称和目标 Secret 是否已被占用。
        return new ResponseData<>(management.issue(scope(request, true), request, false));
    }

    /**
     * 更新证书配置。
     *
     * @param request 请求参数
     * @return 统一响应，数据类型为 Status
     */
    @Operation(summary = "更新证书配置")
    @PostMapping("/update")
    public ResponseData<Status> update(@RequestBody Issue request) {
        // 走更新流程核对现有证书的归属和版本，不能借更新更换目标 Secret。
        return new ResponseData<>(management.issue(scope(request, true), request, true));
    }

    /**
     * 触发证书续期。
     *
     * @param action 操作类型
     * @return 统一响应，数据类型为 Status
     */
    @Operation(summary = "触发证书续期")
    @PostMapping("/renew")
    public ResponseData<Status> renew(@RequestBody Action action) {
        // 续期使用现有证书配置，租户请求须重新核对当前签发策略。
        return new ResponseData<>(management.renew(scope(action, true), action));
    }

    /**
     * 删除证书。
     *
     * @param action 操作类型
     * @return 操作状态，不携带业务数据
     */
    @Operation(summary = "删除证书")
    @PostMapping("/delete")
    public ResponseData<Void> delete(@RequestBody Action action) {
        // 删除前按写入权限解析范围，实际删除还要核对证书归属和资源版本。
        management.delete(scope(action, true), action);
        return new ResponseData<>();
    }
}
