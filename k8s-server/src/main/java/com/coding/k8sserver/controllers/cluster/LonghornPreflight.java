package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.image.ImageReference;
import com.coding.common.models.k8s.dto.LonghornPlan;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.coding.common.models.k8s.dto.LonghornPlan.*;

/** 只有管理员主动预检和安装/升级时才建短命 Pod。只读宿主机，不安装软件、不创建目录。 */
final class LonghornPreflight {
    private static final String PROBE_NS = "kube-system";
    private static final String SCRIPT = """
            set -eu
            fail() { echo "$1"; exit 1; }
            test -x /sbin-host/iscsiadm || fail '未安装 iscsiadm，请安装 open-iscsi 或 iscsi-initiator-utils'
            pidof iscsid >/dev/null || fail '请启动 iscsid 服务'
            test -d /sys/class/iscsi_transport/tcp || fail '缺少 iSCSI TCP 支持，请加载 iscsi_tcp'
            awk -v path="$1" '
              $5 == "/" {root=$3}
              $5 == "/" || $5 == "/var" || $5 == "/var/lib" || $5 == "/var/lib/kubelet" {
                if (length($5) >= longest) {longest=length($5); shared=($0 ~ / shared:[0-9]+ /)}
              }
              $5 == path {disk=$3; valid=($4=="/" && $6 ~ /^rw(,|$)/ && $0 ~ / - (ext4|xfs) /)}
              END {
                if (!shared) {print "kubelet 目录未开启共享挂载传播"; exit 1}
                if (!valid || disk==root) {print "需要独立、读写的 ext4 或 XFS 挂载点，不能使用根分区或绑定子目录"; exit 1}
              }' /proc/1/mountinfo
            if [ "$2" = new ]; then
              ls -A /disk >/dev/null || fail '无法读取数据盘，请检查挂载和权限'
              test -z "$(ls -A /disk | grep -vx lost+found)" || fail '数据盘非空，请选用空盘，平台不会覆盖原数据'
            fi
            df -Pk /disk | awk 'NR==2 {print "可用 " int($4/1048576) " GiB / " int($2/1048576) " GiB";
              if ($4*100 <= $2*25) {print "可用空间须高于 25%"; exit 1}} END {if (NR<2) exit 1}'
            test -x /sbin-host/mount.nfs || echo '未安装 NFS 客户端，仅建议使用 RWO'
            """;

    static String blocked(Node n) {
        if (n == null || n.getStatus() == null || n.getStatus().getNodeInfo() == null) return "节点不存在或尚未上报系统信息";
        var info = n.getStatus().getNodeInfo();
        if (!"linux".equals(info.getOperatingSystem()) || !List.of("amd64", "arm64").contains(info.getArchitecture()))
            return "仅支持 Linux amd64 / arm64 节点";
        if (String.valueOf(info.getKernelVersion()).toLowerCase(Locale.ROOT).matches(".*(microsoft|wsl).*"))
            return "不使用 WSL 节点承载 Longhorn";
        if (n.getStatus().getConditions().stream().noneMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()))
                || Boolean.TRUE.equals(n.getSpec().getUnschedulable())) return "节点未就绪或已暂停调度";
        if (n.getSpec().getTaints().stream().anyMatch(t -> !"PreferNoSchedule".equals(t.getEffect())))
            return "节点有禁止调度或驱逐污点，请选择其他节点";
        return null;
    }

    static Pod pod(String node, String path, String image, boolean existing) {
        return new PodBuilder().withNewMetadata().withGenerateName("platform-longhorn-check-").withNamespace(PROBE_NS)
                .addToLabels("platform.coding/probe", "longhorn").endMetadata()
                .withNewSpec().withNodeName(node).withHostPID(true).withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false).withEnableServiceLinks(false)
                .withActiveDeadlineSeconds(60L).withTerminationGracePeriodSeconds(1L)
                .addNewVolume().withName("disk").withNewHostPath().withPath(path).withType("Directory").endHostPath().endVolume()
                .addNewVolume().withName("tools").withNewHostPath().withPath("/usr/sbin").withType("Directory").endHostPath().endVolume()
                .addNewContainer().withName("check").withImage(image).withImagePullPolicy("IfNotPresent")
                .withCommand("sh", "-ec", SCRIPT, "check", path, existing ? "existing" : "new")
                .withNewSecurityContext().withPrivileged(false).withReadOnlyRootFilesystem(true)
                .withAllowPrivilegeEscalation(false).withNewCapabilities().addToDrop("ALL").endCapabilities()
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewVolumeMount().withName("disk").withMountPath("/disk").withReadOnly(true).endVolumeMount()
                .addNewVolumeMount().withName("tools").withMountPath("/sbin-host").withReadOnly(true).endVolumeMount()
                .endContainer().endSpec().build();
    }

    static Report inspect(KubernetesClient client, LonghornPlan plan, String host, String project) {
        plan.validate();
        String image = ImageReference.parse(PROBE_IMAGE).mirror(host, project);
        var results = new ArrayList<Result>();
        try (var pool = Executors.newFixedThreadPool(Math.min(10, plan.nodes().size()))) {
            var checks = plan.nodes().stream().map(name -> pool.submit(() -> {
                try {
                    Node n = client.nodes().withName(name).get();
                    String reason = blocked(n);
                    if (reason != null) return new Result(name, false, reason);
                    boolean existing = LonghornLifecycle.owned(n);
                    return check(client, name, pod(name, plan.diskPath(), image, existing));
                } catch (Exception e) {
                    return new Result(name, false, "预检失败：" + e.getMessage());
                }
            })).toList();
            for (var check : checks) results.add(check.get());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Longhorn 预检被中断", e);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new IllegalStateException("Longhorn 预检异常", e);
        }
        return new Report(results);
    }

    private static Result check(KubernetesClient client, String name, Pod pod) {
        var pods = client.pods().inNamespace(PROBE_NS);
        var created = pods.resource(pod).create();
        var resource = pods.withName(created.getMetadata().getName());
        try {
            var done = resource.waitUntilCondition(p -> p != null && p.getStatus() != null
                    && ("Succeeded".equals(p.getStatus().getPhase()) || "Failed".equals(p.getStatus().getPhase())
                    || p.getStatus().getContainerStatuses().stream().anyMatch(c -> c.getState().getWaiting() != null
                    && "ImagePullBackOff".equals(c.getState().getWaiting().getReason()))), 70, TimeUnit.SECONDS);
            var status = done.getStatus();
            if ("DeadlineExceeded".equals(status.getReason())) return new Result(name, false, "请检查挂载目录是否存在，以及预检镜像能否拉取");
            if ("Pending".equals(status.getPhase())) return new Result(name, false, "无法拉取预检镜像 " + pod.getSpec().getContainers().getFirst().getImage());
            return new Result(name, "Succeeded".equals(status.getPhase()), resource.getLog().strip());
        } finally {
            pods.resource(created).delete();
        }
    }
}
