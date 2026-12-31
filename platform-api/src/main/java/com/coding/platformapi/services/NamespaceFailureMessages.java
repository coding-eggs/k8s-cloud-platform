package com.coding.platformapi.services;

import com.coding.data.mapper.auth.NamespaceRequestMapper.RecoveryRow;
import com.coding.data.models.auth.NamespaceRequest;
import com.coding.data.models.auth.PlatformTenantNamespace;
import org.springframework.beans.BeanUtils;

import java.util.Objects;
import java.util.Set;

/** 统一申请、分配和历史查询可见的失败原因。只保留已知业务提示，历史记录不回写。 */
final class NamespaceFailureMessages {
    private static final String EXECUTION_FAILED = "申请执行失败，请核对命名空间和配额状态";
    private static final String ALLOCATION_FAILED = "命名空间分配未完成，请核对资源和授权状态";
    private static final String WAITING = "等待集群确认配额执行结果";
    private static final String CLOSED = "结束执行：";
    private static final String PREVIOUS = "；上次执行：";

    // 申请开通时也会执行分配，两个入口都需要识别 UID、归属和授权冲突。
    private static final Set<String> ALLOCATION = Set.of(
            "集群暂不可用", "集群连接失败", "目标集群不可用", "租户已禁用或删除",
            "截止时间必须晚于当前时间", "分配状态已变化或仍在执行，请稍后再试", "原分配已失效，请刷新",
            "分配已进入回收流程", "分配的空间已被重建", "无法确认申请创建的命名空间 UID",
            "无法记录分配的空间 UID", "原空间不存在或已被重建，请核对后再试", "本次分配已被其他任务接替，请刷新",
            "授权前空间已改变，请核实原空间 UID", "分配失败",
            "调用 k8s-server 失败，请检查执行面服务状态", "无权访问该命名空间");

    private static final Set<String> EXECUTION = Set.of(
            "申请截止时间已过", "空间归属已变化", "无法确认本次申请创建的命名空间 UID", "命名空间 UID 已变化",
            "原空间分配已失效", "续期目标已变化或正在回收", "分配已到期", "GPU 申请的目标分配已变化",
            "GPU 申请关联的命名空间 UID 已变化", "GPU 张数必须为正整数", "空间有多份配额，请核对其他约束",
            "配额尚未生效或存在其他配额约束", "等待 Kubernetes 确认常规配额", "等待集群确认 GPU 配额",
            "等待 Kubernetes 更新 ResourceQuota 状态", "等待集群确认超时，请核对当前额度后重试",
            "原命名空间已回收", "无法确认 GPU 可分配总量，请刷新后重试", "GPU 配额上限超过集群可分配总量");

    // 冒号后可能是规格、资源名或集群返回的任意文本。只保留已知的表单字段。
    private static final Set<String> QUOTA_REASONS = Set.of(
            "当前上限已变化，请重新核对", "配额尚未生效", "常规配额尚未生效", "GPU 配额尚未生效",
            "GPU 规格、执行能力或空间身份已变化", "GPU 配额版本或原上限已变化，请重新核对",
            "GPU 配额版本或原上限已变化", "GPU 配额回读与审批目标不符");

    // 分配和回收共用 lifecycle_error，保留回收任务给出的处理指引。
    private static final Set<String> RECOVERY = Set.of(
            "受保护空间，已停止回收操作", "缺少原空间 UID", "原空间不存在或 UID 已改变，请核对",
            "空间上的分配 ID 或原申请标识不符", "命名空间正在删除", "分配记录发生变化", "回收配额归属不符",
            "原角色模板不存在，请核对分配", "同名 RoleBinding 的角色、主体数量或状态与分配不符",
            "RoleBinding 绑定的服务账号与分配不符", "存在同名回收配额，归属不符", "正在等待 Pod 数量配额生效",
            "空间 UID 已改变", "有 Pod 使用临时 PVC，需先迁移数据", "存在由 Pod 持有的 PVC，需先迁移数据",
            "无法确认空间的唯一分配，请核实归属", "无法验证回收配额的准入结果，请核对集群权限和准入策略",
            "集群仍允许创建 Pod，等待回收配额生效", "集群操作失败，请核对集群连接和访问权限",
            "等待集群完成删除，请检查剩余资源和 finalizer", "续期时间已过，等待撤销访问");

    private NamespaceFailureMessages() {
    }

    /** 同一批次可能仍在等待配额确认，此时不能提示用户执行已失败。 */
    static String execution(String message, String status) {
        String text = Objects.toString(message, "");
        if (EXECUTION.contains(text) || ALLOCATION.contains(text)) {
            return text;
        }
        int separator = text.indexOf('：');
        String reason = separator < 0 ? text : text.substring(0, separator);
        if (QUOTA_REASONS.contains(reason)) {
            String key = separator < 0 ? "" : text.substring(separator + 1);
            return NamespaceRequestService.QUOTAS.contains(key) ? text : reason;
        }
        if (text.startsWith("无法确认 GPU 规格 ") && text.endsWith(" 的可分配总量，请刷新后重试")) {
            return "无法确认 GPU 可分配总量，请刷新后重试";
        }
        if (text.startsWith("GPU 规格 ") && text.contains(" 张超过集群可分配总量 ")) {
            return "GPU 配额上限超过集群可分配总量";
        }
        return "PROVISIONING".equals(status) ? WAITING : EXECUTION_FAILED;
    }

    /** 结束原因由审批人填写，旧异常只取可展示的部分，避免二次落库。 */
    static String closed(String reason, String previous) {
        String last = previous == null || previous.isEmpty() ? "" : execution(previous, "EXEC_FAILED");
        return CLOSED + reason + PREVIOUS + last;
    }

    /** 只解析已人工结束且格式符合原审批约束的记录，其他状态不信任拼接文本。 */
    static NamespaceRequest requestView(NamespaceRequest row) {
        String text = row.getExecutionError();
        if (text == null) {
            return row;
        }
        NamespaceRequest view = new NamespaceRequest();
        BeanUtils.copyProperties(row, view, "executionError");
        int boundary = text.indexOf(PREVIOUS);
        if ("EXEC_CLOSED".equals(row.getStatus()) && text.startsWith(CLOSED)
                && boundary > CLOSED.length() && boundary <= CLOSED.length() + 500) {
            view.setExecutionError(closed(text.substring(CLOSED.length(), boundary),
                    text.substring(boundary + PREVIOUS.length())));
        } else {
            view.setExecutionError(execution(text, row.getStatus()));
        }
        return view;
    }

    static String allocation(String message) {
        if (message == null) {
            return "分配失败";
        }
        return ALLOCATION.contains(message) ? message : ALLOCATION_FAILED;
    }

    private static String lifecycle(String message, String state) {
        if (message == null || RECOVERY.contains(message) || ALLOCATION.contains(message)) {
            return message;
        }
        return "ALLOCATION_FAILED".equals(state) || "ALLOCATING".equals(state)
                ? ALLOCATION_FAILED : "命名空间操作未完成，请核对资源状态";
    }

    /** 不改变事务中 Mapper 复用的分配对象，避免展示文案进入后续更新。 */
    static PlatformTenantNamespace allocationView(PlatformTenantNamespace row) {
        if (row.getLifecycleError() == null) {
            return row;
        }
        PlatformTenantNamespace view = new PlatformTenantNamespace();
        BeanUtils.copyProperties(row, view, "lifecycleError");
        view.setLifecycleError(lifecycle(row.getLifecycleError(), row.getLifecycle()));
        return view;
    }

    static RecoveryRow recoveryView(RecoveryRow row) {
        String message = lifecycle(row.lifecycleError(), row.lifecycle());
        return new RecoveryRow(row.id(), row.tenantId(), row.tenantName(), row.clusterId(), row.clusterName(),
                row.namespace(), row.expiresAt(), row.lifecycle(), message, row.lifecycleAttemptAt(), row.requested());
    }
}
