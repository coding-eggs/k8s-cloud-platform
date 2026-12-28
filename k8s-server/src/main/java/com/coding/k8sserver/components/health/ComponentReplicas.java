package com.coding.k8sserver.components.health;

import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.apps.DaemonSet;
import io.fabric8.kubernetes.api.model.apps.DaemonSetStatus;
import io.fabric8.kubernetes.api.model.apps.DaemonSetUpdateStrategy;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentStatus;
import io.fabric8.kubernetes.api.model.apps.StatefulSet;
import io.fabric8.kubernetes.api.model.apps.StatefulSetStatus;
import io.fabric8.kubernetes.api.model.apps.StatefulSetUpdateStrategy;

import java.util.Objects;

/**
 * 就绪数与更新进度分开上报。滚动期间的实际副本总数不能充当期望数。
 *
 * @param ready 已就绪副本数
 * @param desired 期望副本数
 * @param pending 副本更新尚未完成的提示
 */
record ComponentReplicas(Integer ready, Integer desired, String pending) {
    /** 读取工作负载的副本信息。 */
    static ComponentReplicas read(HasMetadata workload) {
        return switch (workload) {
            case Deployment d -> {
                int desired = Objects.requireNonNullElse(d.getSpec().getReplicas(), 1);
                DeploymentStatus s = d.getStatus();
                if (s == null) {
                    yield new ComponentReplicas(null, desired, null);
                }
                // 先确认控制器已处理当前版本，再判断是否仍有旧副本未退出。
                String pending = updating(d, s.getObservedGeneration(), s.getUpdatedReplicas(), desired);
                if (pending == null && s.getReplicas() != null && s.getReplicas() > desired) {
                    pending = "旧副本尚未退出。";
                }
                yield counts(s.getReadyReplicas(), desired, s.getAvailableReplicas(), pending);
            }
            case StatefulSet sts -> {
                int desired = Objects.requireNonNullElse(sts.getSpec().getReplicas(), 1);
                StatefulSetStatus s = sts.getStatus();
                if (s == null) {
                    yield new ComponentReplicas(null, desired, null);
                }
                StatefulSetUpdateStrategy strategy = sts.getSpec().getUpdateStrategy();
                int partition = strategy == null || strategy.getRollingUpdate() == null ? 0
                        : Objects.requireNonNullElse(strategy.getRollingUpdate().getPartition(), 0);
                int target = strategy != null && "OnDelete".equals(strategy.getType()) ? 0 : desired - partition;
                // 分区内的旧副本和手动删除策略无需自动更新，但仍需计入可用性判断。
                yield counts(s.getReadyReplicas(), desired, s.getAvailableReplicas(),
                        updating(sts, s.getObservedGeneration(), s.getUpdatedReplicas(), target));
            }
            case DaemonSet ds -> {
                DaemonSetStatus s = ds.getStatus();
                if (s == null || s.getDesiredNumberScheduled() == null) {
                    yield new ComponentReplicas(null, null, null);
                }
                int desired = s.getDesiredNumberScheduled();
                int target = isOnDelete(ds) ? 0 : desired;
                // 节点服务按应调度节点数核对可用性，手动删除策略不等待自动替换。
                yield counts(s.getNumberReady(), desired, s.getNumberAvailable(),
                        updating(ds, s.getObservedGeneration(), s.getUpdatedNumberScheduled(), target));
            }
            default -> throw new IllegalArgumentException("不支持的工作负载类型");
        };
    }

    /** 安装验收和运行期诊断共用手动删除策略判断，未指定策略时按滚动更新处理。 */
    static boolean isOnDelete(DaemonSet ds) {
        DaemonSetUpdateStrategy strategy = ds.getSpec() == null ? null : ds.getSpec().getUpdateStrategy();
        return strategy != null && "OnDelete".equals(strategy.getType());
    }

    private static ComponentReplicas counts(Integer ready, int desired, Integer available, String pending) {
        int n = Objects.requireNonNullElse(ready, 0);
        if (pending == null && n >= desired && available != null && available < desired) {
            pending = "副本已就绪，正在等待可用性检查。";
        }
        return new ComponentReplicas(n, desired, pending);
    }

    private static String updating(HasMetadata workload, Long observed, Integer updated, int target) {
        Long generation = workload.getMetadata().getGeneration();
        if (generation != null && (observed == null || observed < generation)) {
            return "控制器尚未处理最新配置。";
        }
        if ((observed != null || updated != null) && Objects.requireNonNullElse(updated, 0) < target) {
            return "仍有副本未更新到目标版本。";
        }
        return null;
    }
}
