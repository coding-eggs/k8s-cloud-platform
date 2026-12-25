package com.coding.platformapi.components;

import com.coding.common.models.k8s.dto.ComponentHealth.Target;
import com.coding.platformapi.models.ComponentStatusDTO;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 安装判据只负责识别组件。识别后，再按实际安装位置检查控制器和节点代理。
 * 同一个组件可以有多个 DaemonSet，各自的目标节点可能完全不同。
 */
public final class ComponentWorkloads {
    private ComponentWorkloads() {}

    /**
     * 标识待探测对象及其是否必需。
     *
     * @param target 探测目标
     * @param required 是否必须存在
     */
    public record Probe(Target target, boolean required) {}

    /** 列出判断指定组件状态时需要观测的工作负载。 */
    public static List<Probe> forComponent(ComponentStatusDTO row) {
        String ns = row.getNamespace();
        String code = row.getCode();
        String primary = row.getWorkloadName();
        if (ns == null || primary == null || row.getWorkloadKind() == null) {
            return List.of();
        }
        // 外部 GPU Operator 的控制器由专用预检提供。不能把任意命名空间传给通用探测。
        if ("gpu-operator".equals(code) && !"gpu-operator".equals(ns)) {
            return List.of();
        }
        Probes probes = new Probes(code, row.getInstalledChartVersion() != null);
        probes.add(ns, row.getWorkloadKind(), true, primary);
        switch (code) {
            case "prometheus-operator" -> {
                // Prometheus/Alertmanager 的 StatefulSet 由 Operator 生成，Helm 清单里只有 CR。
                if (primary.endsWith("-operator")) {
                    String base = primary.substring(0, primary.length() - "-operator".length());
                    probes.core(ns, "statefulset", "prometheus-" + base + "-prometheus",
                            "alertmanager-" + base + "-alertmanager");
                }
                probes.nodes(ns, "platform-kps-prometheus-node-exporter");
                probes.core(ns, "deployment", "platform-kps-kube-state-metrics");
                if (row.isThanosInstall()) {
                    probes.core(ns, "deployment", "platform-thanos-query");
                    probes.core(ns, "statefulset", "platform-thanos-compactor", "platform-thanos-receive",
                            "platform-thanos-storegateway");
                }
            }
            case "istio" -> {
                probes.core(ns, "deployment", "external-gateway");
                probes.nodes(ns, "istio-cni-node", "ztunnel");
            }
            case "calico" -> {
                probes.core(ns, "deployment", "calico-kube-controllers");
                probes.nodes(ns, "calico-node");
                probes.add(ns, "daemonset", false, "csi-node-driver");
                if ("calico-system".equals(ns)) {
                    probes.add("tigera-operator", "deployment", false, "tigera-operator");
                }
            }
            case "csi-driver-nfs" -> {
                probes.core(ns, "deployment", "snapshot-controller");
                probes.nodes(ns, "csi-nfs-node");
            }
            case "longhorn" -> {
                probes.core(ns, "deployment", "longhorn-driver-deployer", "longhorn-ui");
                probes.nodes(ns, "longhorn-manager", "longhorn-csi-plugin");
                probes.add(ns, "daemonset", false, "engine-image-*");
            }
            case "gpu-operator" -> {
                // 外部 NFD、纯 Linux 集群和未启用的驱动没有相应的 DaemonSet。
                probes.add(ns, "daemonset", false, "platform-gpu-operator-node-feature-discovery-worker",
                        "platform-wsl-dra-kubelet-plugin", "nvidia-*", "gpu-feature-discovery");
            }
            case "tekton" -> {
                probes.core(ns, "deployment", "tekton-pipelines-webhook");
                String operator = ComponentRecipeCatalog.TEKTON_OPERATOR_FULLNAME;
                probes.core("tekton-operator", "deployment", operator, operator + "-webhook");
            }
            case "cert-manager" -> probes.core(ns, "deployment", primary + "-cainjector", primary + "-webhook");
            case "otel-operator" -> {
                probes.core(OtelObjects.NAMESPACE, "deployment", OtelObjects.GATEWAY_SERVICE);
                if (row.isTempoInstall()) {
                    probes.core(OtelObjects.NAMESPACE, "statefulset", "platform-tempo");
                }
            }
            case "seaweedfs" -> {
                probes.core(ns, "statefulset", "seaweedfs-volume", "seaweedfs-filer");
                probes.core(ns, "deployment", "seaweedfs-s3");
            }
            case "harbor" -> {
                probes.core(ns, "deployment", "harbor-jobservice", "harbor-registry", "harbor-portal");
                probes.add(ns, "statefulset", false, "harbor-database", "harbor-redis");
            }
            // metrics-server 只有主 Deployment。
        }
        return probes.targets.values().stream().toList();
    }

    /** 组件关联的探测目标集合。 */
    private static final class Probes {
        private final String code;
        private final boolean managed;
        private final Map<Target, Probe> targets = new LinkedHashMap<>();

        private Probes(String code, boolean managed) {
            this.code = code;
            this.managed = managed;
        }

        void nodes(String ns, String... names) {
            add(ns, "daemonset", managed, names);
        }

        void core(String ns, String kind, String... names) {
            add(ns, kind, managed, names);
        }

        // 仅对平台实际安装的固定工作负载报缺失，不要求外部安装具有相同的可选组件。
        void add(String ns, String kind, boolean required, String... names) {
            for (String name : names) {
                Target target = new Target(code, ns, kind, name, null, null);
                targets.putIfAbsent(target, new Probe(target, required));
            }
        }
    }
}
