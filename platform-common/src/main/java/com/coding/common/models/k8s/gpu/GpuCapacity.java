package com.coding.common.models.k8s.gpu;

import com.coding.common.models.k8s.dto.NodeDTO;

/** 规格目录和命名空间配额共享同一口径。已占用的卡仍计入总量。 */
public final class GpuCapacity {
    private GpuCapacity() {}

    /** 判断运行环境是否满足 GPU 使用条件。 */
    public static boolean supportedRuntime(NodeDTO node) {
        return "linux".equalsIgnoreCase(node.getOs()) && node.getContainerRuntimeVersion() != null
                && node.getContainerRuntimeVersion().matches("(containerd|cri-o|crio)://.+");
    }

    /** 判断资源是否计入可用容量。 */
    public static boolean contributes(NodeDTO node) {
        return supportedRuntime(node) && "True".equals(node.getStatus()) && !Boolean.TRUE.equals(node.getUnschedulable());
    }

    /** 检查申请量是否超过 GPU 限制。 */
    public static void checkLimit(String specId, long target, Long allocatable) {
        if (target == 0) {
            return;
        }
        if (allocatable == null) {
            throw new IllegalArgumentException("无法确认 GPU 规格 " + specId + " 的可分配总量，请刷新后重试");
        }
        if (target > allocatable) {
            throw new IllegalArgumentException("GPU 规格 " + specId + " 的配额上限 " + target
                    + " 张超过集群可分配总量 " + allocatable + " 张");
        }
    }
}
