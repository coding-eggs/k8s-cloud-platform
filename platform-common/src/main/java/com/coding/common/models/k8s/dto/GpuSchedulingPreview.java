package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

/**
 * Counts only. Node names, other tenants' Pod requests and resource identities stay server-side.
 *
 * @param observedAt 观测时间
 * @param candidates 候选节点数
 * @param matched 匹配节点数
 * @param maxFree 单个节点的最大空闲 GPU 数量，容量未知时为空
 * @param excluded 按排除原因统计的节点数
 * @param perPod 每个 Pod 的申请量
 * @param directBindingError 直接绑定检查错误
 * @param notes 调度提示
 */
public record GpuSchedulingPreview(String observedAt, int candidates, int matched, Long maxFree, Map<String,Integer> excluded,
                                   long perPod, String directBindingError, List<String> notes) {}
