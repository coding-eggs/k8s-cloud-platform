package com.coding.k8sserver.controllers.cluster;

import com.coding.common.models.image.ImageReference;
import com.coding.common.models.k8s.dto.LonghornPlan;
import io.fabric8.kubernetes.api.model.Event;
import io.fabric8.kubernetes.api.model.EventList;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeSystemInfo;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.PodList;
import io.fabric8.kubernetes.api.model.PodStatus;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import static com.coding.common.models.k8s.dto.LonghornPlan.*;

/** 只有管理员主动预检和安装/升级时才建短命 Pod。只读宿主机，不安装软件、不创建目录。 */
@Slf4j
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
        if (n == null || n.getStatus() == null || n.getStatus().getNodeInfo() == null) {
            return "节点不存在或尚未上报系统信息";
        }
        NodeSystemInfo info = n.getStatus().getNodeInfo();
        if (!"linux".equals(info.getOperatingSystem()) || !List.of("amd64", "arm64").contains(info.getArchitecture())) {
            return "仅支持 Linux amd64 / arm64 节点";
        }
        if (String.valueOf(info.getKernelVersion()).toLowerCase(Locale.ROOT).matches(".*(microsoft|wsl).*")) {
            return "不使用 WSL 节点承载 Longhorn";
        }
        if (n.getStatus().getConditions().stream().noneMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()))
                || Boolean.TRUE.equals(n.getSpec().getUnschedulable())) {
            return "节点未就绪或已暂停调度";
        }
        if (n.getSpec().getTaints().stream().anyMatch(t -> !"PreferNoSchedule".equals(t.getEffect()))) {
            return "节点有禁止调度或驱逐污点，请选择其他节点";
        }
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

    /** 收集目标节点的安装前检查结果。 */
    static Report inspect(KubernetesClient client, LonghornPlan plan, String host, String project) {
        plan.validate();
        String image = ImageReference.parse(PROBE_IMAGE).mirror(host, project);
        ArrayList<LonghornPlan.Result> results = new ArrayList<Result>();
        int parallelism = Math.min(10, plan.nodes().size());
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(plan.nodes().size()), Thread.ofPlatform().name("longhorn-preflight-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            List<Future<LonghornPlan.Result>> checks = plan.nodes().stream().map(name -> pool.submit(() -> {
                try {
                    Node n = client.nodes().withName(name).get();
                    String reason = blocked(n);
                    if (reason != null) {
                        return new Result(name, false, reason);
                    }
                    boolean existing = LonghornLifecycle.owned(n);
                    return check(client, name, plan.diskPath(), pod(name, plan.diskPath(), image, existing));
                } catch (Exception e) {
                    log.warn("Longhorn 节点 {} 预检失败", name, e);
                    return new Result(name, false, "无法完成预检，请检查节点连接和 kube-system 中创建、读取预检 Pod 的权限");
                }
            })).toList();
            for (Future<LonghornPlan.Result> check : checks) {
                results.add(check.get());
            }
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Longhorn 预检被中断", e);
        } catch (ExecutionException e) {
            throw new IllegalStateException("Longhorn 预检异常", e);
        }
        return new Report(results);
    }

    private static String mountFailure(KubernetesClient client, Pod created, String diskPath) {
        String uid = created.getMetadata().getUid();
        try {
            EventList events = client.v1().events().inNamespace(PROBE_NS).withField("involvedObject.uid", uid).list();
            return mountFailure(events.getItems(), uid, diskPath);
        } catch (RuntimeException unavailable) {
            // 事件查询权限不足时，仍可根据容器退出状态完成预检。
            return null;
        }
    }

    static String mountFailure(List<Event> events, String uid, String path) {
        for (Event event : events) {
            if (!"FailedMount".equals(event.getReason()) || event.getInvolvedObject() == null
                    || !uid.equals(event.getInvolvedObject().getUid())) {
                continue;
            }
            String msg = String.valueOf(event.getMessage());
            if (!msg.contains("volume \"disk\"") && !msg.contains(path)) {
                continue;
            }
            if (msg.contains("does not exist") || msg.contains("no such file or directory")) {
                return "数据盘挂载点 " + path + " 不存在，请先挂载独立磁盘或修改挂载路径";
            }
            if (msg.contains("not a directory")) {
                return "数据盘路径 " + path + " 不是目录，请检查挂载路径";
            }
            return "无法挂载数据盘 " + path + "，请检查挂载状态和目录权限";
        }
        return null;
    }

    /**
     * 核对 Longhorn 安装计划及各节点的准备条件。
     *
     * @param client 访问目标集群的客户端
     * @param name 目标名称
     */
    private static Result check(KubernetesClient client, String name, String diskPath, Pod pod) {
        NonNamespaceOperation<Pod, PodList, PodResource> pods = client.pods().inNamespace(PROBE_NS);
        Pod created = pods.resource(pod).create();
        PodResource resource = pods.withName(created.getMetadata().getName());
        // 探测 Pod 仅供本轮检查使用，读取观测结果失败也要删除。
        try {
            // 挂载失败时容器根本不会启动，Pod 可能一直 Pending。按 UID 查事件，避免等到超时。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(65);
            int delay = 1;
            while (true) {
                Pod current = resource.get();
                if (current == null || !created.getMetadata().getUid().equals(current.getMetadata().getUid())) {
                    return new Result(name, false, "预检 Pod 已被移除，请重新检查");
                }
                PodStatus status = current.getStatus();
                if (status != null && "Succeeded".equals(status.getPhase())) {
                    return new Result(name, true, resource.getLog().strip());
                }
                if (status != null && status.getContainerStatuses().stream().anyMatch(c -> c.getState() != null
                        && c.getState().getWaiting() != null && List.of("ErrImagePull", "ImagePullBackOff", "InvalidImageName")
                        .contains(String.valueOf(c.getState().getWaiting().getReason())))) {
                    return new Result(name, false, "无法拉取预检镜像 " + pod.getSpec().getContainers().getFirst().getImage()
                            + "，请检查镜像是否已同步及节点的仓库访问权限");
                }
                if (status == null || !"Running".equals(status.getPhase())) {
                    String reason = mountFailure(client, created, diskPath);
                    if (reason != null) {
                        return new Result(name, false, reason);
                    }
                }
                if (status != null && "Failed".equals(status.getPhase()) && !"DeadlineExceeded".equals(status.getReason())) {
                    return new Result(name, false, resource.getLog().strip());
                }
                if (System.nanoTime() >= deadline || (status != null && "DeadlineExceeded".equals(status.getReason()))) {
                    return new Result(name, false, "预检超时，请检查数据盘挂载点和预检镜像拉取情况");
                }
                TimeUnit.SECONDS.sleep(delay);
                delay = Math.min(5, delay * 2);
            }
        } catch (InterruptedException e) {
            // 恢复当前线程的中断标记，让外层任务仍能感知取消信号。
            Thread.currentThread().interrupt();
            return new Result(name, false, "预检已中断，请重试");
        } finally {
            pods.resource(created).delete();
        }
    }
}
