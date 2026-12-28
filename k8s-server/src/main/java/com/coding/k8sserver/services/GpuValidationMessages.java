package com.coding.k8sserver.services;

import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** GPU 验收对外诊断。集群的 reason、message 和异常原文只用于识别类别，不能写入提示。 */
final class GpuValidationMessages {
    static final String BACKOFF = "BackoffLimitExceeded：验收任务启动或执行失败，请检查容器状态。";
    static final String LOG_PENDING = "验收容器日志暂时无法归档，将自动重试。";
    static final String CLEANUP_BLOCKED = "Job 清理受阻，请核对原任务身份和资源配置。";
    static final String CLASS_CONFLICT = "已有同名 DeviceClass 与平台规格冲突。";
    static final String GENERIC = "验收受阻，请核对节点、调度和运行环境。";
    private static final String DEADLINE = "DeadlineExceeded：验收任务超时，请检查调度和容器状态。";
    private static final String JOB_FAILED = "JobFailed：验收任务未能正常完成。";

    static final String JOB_MISSING = "原验收 Job 已消失";
    static final String MISSING_TARGET = "缺少测试节点名称、GPU 资源名或型号。";
    static final String NODE_UNAVAILABLE = "测试节点当前无法调度 Pod。";
    static final String UNSUPPORTED_PLATFORM = "当前节点操作系统或架构缺少已核验的 CUDA 镜像";
    static final String TARGET_CHANGED = "测试节点的 GPU 数量、型号或调度条件已变化。";
    static final String NAMESPACE_CONFLICT = "验收命名空间归属不符";
    static final String PRIORITY_CONFLICT = "验收 PriorityClass 的归属或非抢占配置不符";

    static final String WRONG_JOB = "同名 Job 的身份不符";
    static final String JOB_SPEC_CHANGED = "原尝试的目标节点或 Job 清单不符";
    static final String MULTIPLE_PODS = "本次验收创建了多个 Pod，无法确定实际使用的 GPU。";
    static final String UNVERIFIED_JOB = "原 Job 的身份、目标节点或探针清单不符";
    static final String UNVERIFIED_POD = "实际 Pod 的归属或探针清单不符";
    static final String WRONG_NODE = "验收 Pod 未在选定的节点上运行。";

    static final String UNVERIFIED_FAILURE = "无法核对失败探针的实际节点、Pod 状态或镜像摘要。";
    static final String COMPUTE_FAILED = "CUDA 计算执行或逐项数值校验失败";
    static final String MISSING_CDI_HOOK =
            "验收容器启动失败，节点找不到 nvidia-cdi-hook。请核对 CDI 配置中的路径与宿主机 Toolkit 安装路径";
    static final String EXIT_UNCONFIRMED = "验收任务已结束，但无法确认 Pod 和容器是否正常退出。";
    static final String UNVERIFIED_SUCCESS = "无法核对成功探针的实际节点、Pod 状态或镜像摘要。";
    private static final String IMAGE_MISMATCH = "实际镜像 ID 与架构对应的固定清单摘要不符";
    static final String INCOMPLETE_EVIDENCE = "缺少完整的 CUDA 计算结果或 GPU 信息。";
    static final String WRONG_PRODUCT = "实际分配设备的型号与目标规格不符";
    static final String WRONG_MEMORY = "实际设备显存与目标档位不符";
    static final String WRONG_CHECKSUM = "CUDA 数值校验和不符";
    static final String PASSED = "GPU 已完成 CUDA 计算，结果正确。";

    static final String NO_FREE_GPU = "目标节点的该规格 GPU 暂无空闲容量。";
    static final String UNSCHEDULABLE = "验收 Pod 无法调度，请检查节点条件和资源供给。";
    static final String AWAITING_JOB = "验收容器已退出，等待 Job 确认结果。";
    static final String AWAITING_CONTAINER = "等待验收容器启动。";
    static final String AWAITING_SCHEDULING = "等待验收任务调度。";

    static final String NODE_SELECTED = "已选定测试节点，等待调度验收任务。";
    static final String ATTEMPT_MISSING = "原 Job 或选定配置已消失，请核对记录后重新验收";
    static final String RESELECT_NODE = "原测试节点已不可用，正在重新选择节点。";
    static final String UID_CHANGED = "Job UID 已变更，已保留原记录";
    static final String CONFIG_CHANGED = "测试节点的配置发生变化，或缺少完整的计算结果。";
    static final String RETRIES_EXHAUSTED = "多次选择测试节点时，节点状态或空闲 GPU 数量发生变化。请稍后重新验收。";

    // 仅放行平台生成的完整文本。历史调度消息可能混入集群返回的节点和资源详情。
    private static final Set<String> FIXED = Set.of(
            LOG_PENDING, CLEANUP_BLOCKED, CLASS_CONFLICT, GENERIC, JOB_MISSING, MISSING_TARGET,
            NODE_UNAVAILABLE, UNSUPPORTED_PLATFORM, TARGET_CHANGED, NAMESPACE_CONFLICT,
            PRIORITY_CONFLICT, WRONG_JOB, JOB_SPEC_CHANGED, MULTIPLE_PODS, UNVERIFIED_JOB,
            UNVERIFIED_POD, WRONG_NODE, UNVERIFIED_FAILURE, COMPUTE_FAILED, MISSING_CDI_HOOK,
            EXIT_UNCONFIRMED, UNVERIFIED_SUCCESS, IMAGE_MISMATCH, INCOMPLETE_EVIDENCE, WRONG_PRODUCT,
            WRONG_MEMORY, WRONG_CHECKSUM, PASSED, NO_FREE_GPU, UNSCHEDULABLE, AWAITING_JOB,
            AWAITING_CONTAINER, AWAITING_SCHEDULING, NODE_SELECTED, ATTEMPT_MISSING, RESELECT_NODE,
            UID_CHANGED, CONFIG_CHANGED, RETRIES_EXHAUSTED);
    private static final Map<String, String> LEGACY = Map.of(
            "代表节点的实际设备已完成 CUDA 运算并通过数值校验", PASSED,
            "已选择代表节点，等待调度验收 Job", NODE_SELECTED,
            "代表节点不再可用，等待重新选点", RESELECT_NODE,
            "代表节点配置变化或计算证据不完整", CONFIG_CHANGED);
    private static final Map<String, String> STARTUP = Map.of(
            "ImagePullBackOff", "镜像拉取多次失败，请检查镜像仓库和拉取权限。",
            "ErrImagePull", "验收镜像拉取失败，请检查镜像仓库和拉取权限。",
            "InvalidImageName", "验收镜像名称无效。",
            "CreateContainerConfigError", "验收容器配置错误。",
            "CreateContainerError", "验收容器创建失败，请检查节点运行时。",
            "RunContainerError", "验收容器启动失败，请检查节点运行时和 CDI 配置。",
            "CrashLoopBackOff", "验收容器反复退出。");
    private static final Pattern HTTP = Pattern.compile(
            "^(Kubernetes 操作待恢复|Kubernetes 拒绝创建验收(?:资源| Job))（(?<code>-?[0-9]{1,3})）");

    private GpuValidationMessages() {
    }

    /** 只处理明确的启动错误，拉取中、初始化中及未知等待原因由调度流程继续观察。 */
    static String startup(String reason) {
        String hint = STARTUP.get(Objects.toString(reason, ""));
        return hint == null ? null : reason + "：" + hint;
    }

    /** Job 的未知失败类别统一使用固定提示，禁止拼接集群返回的原文。 */
    static String jobFailure(String reason) {
        return switch (Objects.toString(reason, "")) {
            case "BackoffLimitExceeded" -> BACKOFF;
            case "DeadlineExceeded" -> DEADLINE;
            default -> JOB_FAILED;
        };
    }

    static String denied(int code) {
        return "Kubernetes 拒绝创建验收资源（" + code + "）。";
    }

    static String recovery(int code) {
        return "Kubernetes 操作待恢复（" + code + "），将自动重试。";
    }

    /** 旧记录可能包含上游全文。只提取允许的错误码并重新生成提示，不改写历史数据。 */
    static String visible(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        if (FIXED.contains(stored)) {
            return stored;
        }
        if (LEGACY.containsKey(stored)) {
            return LEGACY.get(stored);
        }
        Matcher http = HTTP.matcher(stored);
        if (http.find()) {
            int code = Integer.parseInt(http.group("code"));
            return stored.startsWith("Kubernetes 操作待恢复") ? recovery(code) : denied(code);
        }
        if (stored.startsWith("已有同名 DeviceClass")) {
            return CLASS_CONFLICT;
        }
        if (stored.startsWith("Job 清理受阻")) {
            return CLEANUP_BLOCKED;
        }
        String category = stored.replaceFirst("(?s)[ ：].*$", "");
        String startup = startup(category);
        if (startup != null) {
            return startup;
        }
        return switch (category) {
            case "BackoffLimitExceeded", "DeadlineExceeded", "JobFailed" -> jobFailure(category);
            default -> GENERIC;
        };
    }
}
