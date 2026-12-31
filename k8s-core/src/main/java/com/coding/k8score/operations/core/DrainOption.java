package com.coding.k8score.operations.core;

/** 节点驱逐预览和执行共用的选项。调用方只加入本次请求明确允许的操作。 */
public enum DrainOption {
    /** 允许驱逐含 emptyDir 的 Pod，移除 Pod 时会丢失卷内的临时数据。 */
    ALLOW_EMPTY_DIR,

    /** 仅在 Kubernetes 明确因 Pod 中断预算拒绝驱逐时允许尝试删除 Pod。 */
    FORCE_ON_PDB
}
