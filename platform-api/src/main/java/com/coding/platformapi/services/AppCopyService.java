package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformAppCopyMapper;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppCopy;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.models.AppCopyRequest;
import com.coding.platformapi.models.ApplicationCreateRequest;
import com.coding.platformapi.models.ApplicationView;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.Date;
import java.util.Objects;

/** 校验应用复制请求，读取源应用快照并建立目标应用的复制关系。 */
@Service
@RequiredArgsConstructor
public class AppCopyService {
    private final PlatformApplicationMapper apps;
    private final PlatformAppReleaseMapper releases;
    private final PlatformAppServiceMapper services;
    private final PlatformAppCopyMapper copies;
    private final AppCopyBindings bindings;
    private final AppControlPlaneGuard controlPlane;

    /**
     * 核对源应用和目标范围，创建应用副本并处理依赖绑定。
     *
     * @param request 源应用、复制目标和依赖绑定方案
     * @param tenantId 租户标识
     * @param operator 创建副本的用户标识
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public ApplicationView create(AppCopyRequest request, String tenantId, String operator) {
        validate(request, tenantId);
        // 先锁源应用，再读去重记录和当前线上版本。等待重复请求提交后，重试会读到它的目标。
        PlatformApplication source = apps.selectByIdForUpdate(request.appId());
        if (source == null || source.getDeletedAt() != null || !tenantId.equals(source.getTenantId())
                || apps.selectAccessibleById(source.getId(), tenantId) == null) {
            throw error("来源应用不存在或不属于当前租户");
        }
        // 重放或新建复制请求前，都要锁住目标租户仍有效的命名空间分配。
        if (copies.lockTargetAllocation(tenantId, request.targetClusterId(), request.targetNamespace()) == null) {
            throw new CloudPlatformException(EnumResponseType.NAMESPACE_NOT_ACCESSIBLE,
                    "该租户在目标集群没有可用的命名空间分配，请重新选择");
        }
        // 同一源应用和请求号命中历史记录时，先核对来源版本、目标名称、集群和命名空间，再返回已有应用。
        PlatformAppCopy previous = copies.selectByRequest(source.getId(), request.requestId());
        if (previous != null) {
            PlatformApplication target = AppGuard.require(apps, previous.getTargetAppId(), tenantId);
            // 重放已有复制请求时核对来源版本和目标选项，不能把旧结果用于不同的复制请求。
            if (!Objects.equals(previous.getSourceReleaseNo(), request.releaseNo())
                    || !request.name().trim().equals(target.getName())
                    || !request.targetClusterId().equals(target.getClusterId())
                    || !request.targetNamespace().equals(target.getNamespace())) {
                throw error("此复制请求已用于其他选项，请重新确认");
            }
            return ApplicationService.view(target);
        }

        // 先确认来源仍是指定的线上版本，再把需在目标环境重新绑定的引用整理为待办。
        AppCopyBindings.Prepared draft = bindings.prepare(liveSnapshot(source, request.releaseNo()));
        // 按复制后的服务配置复核控制面调度限制，沿用当前调用者的权限。
        controlPlane.assertAllowed(draft.services());
        ApplicationCreateRequest target = new ApplicationCreateRequest();
        target.setClusterId(request.targetClusterId());
        target.setNamespace(request.targetNamespace());
        target.setName(request.name());
        // 在目标集群和命名空间创建应用草稿，仅写入复制后保留的应用设置。
        ApplicationView created = ApplicationService.insertDraft(apps, target, operator, tenantId,
                draft.settings().isEmpty() ? null : AppSnapshot.JSON.writeValueAsString(draft.settings()));
        // 按目标应用的新标识计算工作负载名称，保存服务前先检查命名冲突。
        AppWorkloadNames.requireAvailable(services, created.getClusterId(), created.getNamespace(),
                created.getId(), created.getSlug(), draft.services().keySet());
        Date now = created.getCreatedAt();
        draft.services().forEach((key, desired) -> {
            PlatformAppService row = new PlatformAppService();
            row.setAppId(created.getId());
            row.setServiceKey(key);
            row.setDesiredJson(AppSnapshot.JSON.writeValueAsString(desired));
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            services.insert(row);
        });
        PlatformAppCopy origin = new PlatformAppCopy();
        origin.setTargetAppId(created.getId());
        origin.setSourceAppId(source.getId());
        origin.setSourceReleaseNo(request.releaseNo());
        origin.setRequestId(request.requestId());
        origin.setPendingJson(draft.pendingJson());
        // 保存复制请求、来源版本和剩余绑定项，供重复请求识别及后续资源绑定。
        copies.insert(origin);
        return created;
    }

    /** 复制内容取自已确认的线上发布快照。当前版本变化或仍有灰度服务时拒绝复制。 */
    private AppSnapshot liveSnapshot(PlatformApplication source, Integer confirmedNo) {
        if ("OFFLINE".equals(source.getStatus())) {
            throw error("来源应用已下线");
        }
        if (source.getLiveReleaseNo() == null || source.getLiveReleaseNo() == 0) {
            throw error("来源应用尚未上线");
        }
        if (!confirmedNo.equals(source.getLiveReleaseNo())) {
            throw error("来源应用的线上版本已变化，请重新核对");
        }
        if (!"READY".equals(source.getStatus())) {
            throw error("来源应用当前没有稳定的线上版本");
        }
        PlatformAppRelease release = releases.selectByNo(source.getId(), confirmedNo);
        if (release == null || !"DEPLOYED".equals(release.getStatus())) {
            throw error("来源发布尚未成功上线");
        }
        if ("OFFLINE".equals(release.getType())) {
            throw error("来源应用已下线");
        }
        AppSnapshot snapshot = AppSnapshot.parse(release.getSnapshotJson());
        if (snapshot.services().isEmpty()) {
            throw error("来源线上版本没有可复制的服务");
        }
        if (!AppCanary.activeKeys(snapshot).isEmpty()) {
            throw error("来源应用正在灰度，请在灰度完成后复制");
        }
        return snapshot;
    }

    private static void validate(AppCopyRequest request, String tenantId) {
        if (tenantId == null || tenantId.isBlank()) {
            throw error("请先选择租户再复制应用");
        }
        if (request.appId() == null || request.appId().isBlank() || request.releaseNo() == null || request.releaseNo() < 1) {
            throw error("请先选择来源应用并核对线上版本");
        }
        if (request.targetClusterId() == null || request.targetClusterId().isBlank()
                || request.targetNamespace() == null || request.targetNamespace().isBlank()) {
            throw error("请选择目标集群和命名空间");
        }
        if (request.name() == null || request.name().isBlank() || request.name().trim().length() > 128) {
            throw error("请填写不超过 128 个字符的目标应用名");
        }
        if (request.requestId() == null || request.requestId().isBlank() || request.requestId().length() > 64) {
            throw error("复制请求标识无效，请重新确认");
        }
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
