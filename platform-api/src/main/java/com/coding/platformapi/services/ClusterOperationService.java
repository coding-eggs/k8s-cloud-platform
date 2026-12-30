package com.coding.platformapi.services;

import com.coding.common.audit.AuditTargetResolver;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.data.models.system.TokenUserInfo;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ComponentUninstallPreview;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.platformapi.models.ComponentOperationQuery;
import com.coding.platformapi.models.ComponentStatusDTO;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;

/** 编排集群组件和准入操作，按当前请求身份校验管理员权限、确定操作人及审计目标。 */
@Service
@RequiredArgsConstructor
public class ClusterOperationService {
    private static final int AUDIT_TARGET_LIMIT = 253;

    private final AuthContext auth;
    private final ClusterService clusters;
    private final ClusterComponentService components;
    private final ComponentInstallService installs;

    /**
     * 仅给管理页的组件状态副本补充镜像源信息，不修改共享探测缓存。
     *
     * @param clusterId 目标集群标识
     * @return 包含平台镜像源、配置问题和警告的组件列表
     */
    public List<ComponentStatusDTO> components(String clusterId) {
        List<ComponentStatusDTO> rows = components.adminStatus(clusterId);
        ImageRegistryService.PlatformSource source = installs.platformImageSource(clusterId);
        for (ComponentStatusDTO row : rows) {
            row.setPlatformImageSource(source.label());
            row.setPlatformImageIssue(source.gate().issue());
            row.setPlatformImageWarning(source.gate().warning());
        }
        return rows;
    }

    /**
     * 仅允许平台管理员发起 Longhorn 节点和数据盘探测。
     *
     * @param request 集群、安装计划及镜像来源
     * @return 节点和数据盘预检报告
     */
    public LonghornPlan.Report longhornPreflight(LonghornPlan.Query request) {
        requirePlatformAdmin();
        return installs.longhornPreflight(request);
    }

    /**
     * 只向平台管理员展示卸载目标及业务占用。
     *
     * @param request 目标集群和组件
     * @return 本次预检可以确认的范围或阻断原因
     */
    public ComponentUninstallPreview uninstallPreflight(ComponentUninstallPreview.Query request) {
        requireUninstallAdmin();
        return installs.uninstallPreflight(request);
    }

    /**
     * 以当前用户提交组件操作，所有卸载和 Longhorn 变更额外要求平台管理员角色。
     *
     * @param request 目标组件和操作参数
     * @return 用于查询进度的操作标识
     */
    public Long applyComponent(ComponentApplyRequest request) {
        if (ComponentAction.UNINSTALL.name().equals(request.getAction())) {
            // 即使客户端直接提交，也不能借用其他组件编码绕过平台视图与管理员要求。
            requireUninstallAdmin();
        } else if ("longhorn".equals(request.getComponentCode())) {
            requirePlatformAdmin();
        }
        // 操作人从当前身份取得，权限检查通过后才提交。
        return installs.apply(request, operator());
    }

    /**
     * 按操作标识查询，未指定标识时按集群和组件查询最近一次成功操作。
     *
     * @param query 操作标识或集群及组件标识
     * @return 匹配的操作记录，未找到时为空
     */
    public PlatformComponentOperation componentOperation(ComponentOperationQuery query) {
        if (query.getOperationId() != null) {
            return installs.get(query.getOperationId());
        }
        return installs.latest(query.getClusterId(), query.getComponentCode());
    }

    /**
     * 以当前用户中止平台侧的组件操作记录。
     *
     * @param id 组件操作标识
     */
    public void abandonComponentOperation(Long id) {
        // 将当前账号与操作 ID 一起传入，供放弃操作时记录执行人。
        installs.abandon(id, operator());
    }

    /**
     * 仅允许平台管理员预检原生准入策略或绑定。
     *
     * @param request 目标集群及拟变更的准入资源
     * @return 变更预检结果
     */
    public NativeAdmissionDTO.Preview previewPolicy(NativeAdmissionDTO.Request request) {
        requirePlatformAdmin();
        return clusters.previewPolicy(request);
    }

    /**
     * 校验管理员权限并在提交前记录审计目标，保留失败时的请求动作。
     *
     * @param request 原生准入策略或绑定变更请求
     */
    public void changePolicy(NativeAdmissionDTO.Request request) {
        // 原生准入策略和绑定的变更仅允许平台管理员执行。
        requirePlatformAdmin();
        // 变更前登记请求动作、资源和集群，执行失败时审计仍能定位目标。
        auditAdmission(request.action() + " " + request.kind() + "/" + request.name(),
                new AuditTargetResolver.Scope(null, request.clusterId(), null));
        // 审计目标登记完成后再向集群提交准入变更。
        clusters.changePolicy(request);
    }

    /**
     * 校验管理员权限后提交准入 Webhook 变更。
     *
     * @param request 目标集群、Webhook 配置和维护动作
     */
    public void changeWebhook(AdmissionWebhookDTO.Request request) {
        requirePlatformAdmin();
        AuditTargetResolver.Scope scope = new AuditTargetResolver.Scope(null, request.clusterId(), null);
        String target = request.type() + "/" + request.configuration() + "/" + request.name();
        // 调用失败时保留请求动作，成功后以执行面返回的实际变更覆盖。
        auditAdmission(request.action() + " " + target, scope);
        // 从执行结果取得实际完成的 Webhook 变更，失败时保留先前登记的请求动作。
        String change = clusters.changeWebhook(request);
        // 用实际动作更新审计目标，集群和 Webhook 标识沿用请求范围。
        auditAdmission(change + " " + target, scope);
    }

    /** 卸载只允许平台视图。租户视图即便保留平台角色也不能查看或操作集群级资源。 */
    private void requireUninstallAdmin() {
        if (requirePlatformAdmin().getTenantInfo() != null) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
    }

    private TokenUserInfo requirePlatformAdmin() {
        TokenUserInfo user = auth.current();
        if (user == null || user.getPlatformRoles() == null || !user.getPlatformRoles().contains("admin")) {
            throw new CloudPlatformException(EnumResponseType.NON_AUTH_ENTRY_POINT);
        }
        return user;
    }

    private String operator() {
        TokenUserInfo user = auth.current();
        return user != null ? user.getUsername() : "unknown";
    }

    private static void auditAdmission(String value, AuditTargetResolver.Scope scope) {
        AuditTargetResolver.setResolvedTarget(value.substring(0, Math.min(AUDIT_TARGET_LIMIT, value.length())), scope);
    }
}
