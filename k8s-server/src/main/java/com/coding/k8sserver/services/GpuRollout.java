package com.coding.k8sserver.services;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.Row;
import io.fabric8.kubernetes.api.model.IntOrString;
import io.fabric8.kubernetes.api.model.apps.DeploymentStrategy;
import io.fabric8.kubernetes.api.model.apps.RollingUpdateDeployment;

/** 应用发布和工作负载共用。检查滚动更新能否启动首个新副本，不预留资源。 */
public final class GpuRollout {
    private GpuRollout() {}

    /** 判断更新期间是否需要额外的 Pod。 */
    public static boolean needsExtraPod(DeploymentStrategy strategy, int replicas) {
        if (replicas <= 0 || (strategy != null && "Recreate".equals(strategy.getType()))) {
            return false;
        }
        RollingUpdateDeployment rolling = strategy == null ? null : strategy.getRollingUpdate();
        // maxSurge 向上取整，maxUnavailable 向下取整。两者取整后都为零时允许停一个旧副本。
        return count(rolling == null ? null : rolling.getMaxSurge(), replicas, true) > 0
                && count(rolling == null ? null : rolling.getMaxUnavailable(), replicas, false) == 0;
    }

    private static long count(IntOrString value, int replicas, boolean roundUp) {
        if (value != null && value.getIntVal() != null) {
            return value.getIntVal();
        }
        String raw = value == null ? "25%" : value.getStrVal();
        if (!raw.endsWith("%")) {
            return Integer.parseInt(raw);
        }
        long scaled = (long) replicas * Integer.parseInt(raw.substring(0, raw.length() - 1));
        return (scaled + (roundUp ? 99 : 0)) / 100;
    }

    /**
     * 核对更新期间新旧副本并存的 GPU 资源需求。
     *
     * @param name 正在进行滚动更新的工作负载名称
     * @param row 目标 GPU 规格的剩余配额及集群可分配总量
     * @param oldCards 旧版本每个副本占用的整卡数
     * @param cards 新版本单个副本启动所需的整卡数
     * @param replicas 计算新旧副本并存需求时计入的旧副本数
     */
    public static void checkOverlap(String name, Row row, long oldCards, long cards, int replicas) {
        boolean quotaShort = row.remaining() != null && row.remaining() < cards;
        boolean supplyShort = row.allocatable() != null && row.allocatable() < oldCards * replicas + cards;
        if (!quotaShort && !supplyShort) {
            return;
        }
        throw new BusinessValidationException(name + " 滚动更新需先启动新副本，" + row.specId()
                + (quotaShort ? " 剩余配额不足" : " 集群整卡总量不足") + "。请预留 " + cards
                + " 张卡及对应额度，或确认允许中断后选择「先释放再更新」。");
    }
}
