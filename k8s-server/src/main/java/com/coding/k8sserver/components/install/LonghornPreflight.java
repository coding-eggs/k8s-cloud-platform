package com.coding.k8sserver.components.install;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.image.ImageReference;
import com.coding.common.models.k8s.dto.LonghornPlan;
import com.coding.common.models.k8s.dto.LonghornPlan.Report;
import com.coding.common.models.k8s.dto.LonghornPlan.Result;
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

import static com.coding.common.models.k8s.dto.LonghornPlan.PROBE_IMAGE;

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

    /** 只接受可调度、已就绪且系统和架构受支持的节点，返回首个阻断原因。 */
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
        if (n.getStatus().getConditions().stream()
                .noneMatch(c -> "Ready".equals(c.getType()) && "True".equals(c.getStatus()))
                || Boolean.TRUE.equals(n.getSpec().getUnschedulable())) {
            return "节点未就绪或已暂停调度";
        }
        if (n.getSpec().getTaints().stream().anyMatch(t -> !"PreferNoSchedule".equals(t.getEffect()))) {
            return "节点有禁止调度或驱逐污点，请选择其他节点";
        }
        return null;
    }

    /** 探测 Pod 绑定到目标节点，只读挂载所选目录，仅对未由平台管理的节点额外检查数据盘为空。 */
    static Pod pod(String node, String path, String image, boolean existing) {
        return new PodBuilder().withNewMetadata().withGenerateName("platform-longhorn-check-").withNamespace(PROBE_NS)
                .addToLabels("platform.coding/probe", "longhorn").endMetadata()
                .withNewSpec().withNodeName(node).withHostPID(true).withRestartPolicy("Never")
                .withAutomountServiceAccountToken(false).withEnableServiceLinks(false)
                .withActiveDeadlineSeconds(60L).withTerminationGracePeriodSeconds(1L)
                .addNewVolume().withName("disk")
                .withNewHostPath().withPath(path).withType("Directory").endHostPath().endVolume()
                .addNewVolume().withName("tools")
                .withNewHostPath().withPath("/usr/sbin").withType("Directory").endHostPath().endVolume()
                .addNewContainer().withName("check").withImage(image).withImagePullPolicy("IfNotPresent")
                .withCommand("sh", "-ec", SCRIPT, "check", path, existing ? "existing" : "new")
                .withNewSecurityContext().withPrivileged(false).withReadOnlyRootFilesystem(true)
                .withAllowPrivilegeEscalation(false).withNewCapabilities().addToDrop("ALL").endCapabilities()
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewVolumeMount().withName("disk").withMountPath("/disk").withReadOnly(true).endVolumeMount()
                .addNewVolumeMount().withName("tools").withMountPath("/sbin-host").withReadOnly(true).endVolumeMount()
                .endContainer().endSpec().build();
    }

    /** 每次预检使用独立线程池，最多并行检查十个节点，按计划中的顺序汇总结果。 */
    static Report inspect(KubernetesClient client, LonghornPlan plan, String host, String project,
                          boolean managedRelease) {
        plan.validate();
        // 根据本次选择的镜像源生成探测镜像，所有节点使用同一镜像。
        String image = ImageReference.parse(PROBE_IMAGE).mirror(host, project);
        List<Result> results = new ArrayList<>();
        int parallelism = Math.min(10, plan.nodes().size());
        try (ThreadPoolExecutor pool = new ThreadPoolExecutor(parallelism, parallelism, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(plan.nodes().size()),
                Thread.ofPlatform().name("longhorn-preflight-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy())) {
            // 先提交所有节点，再按原顺序等待，单个节点的探测失败仍保留其他节点的结果。
            List<Future<Result>> checks = plan.nodes().stream()
                    .map(name -> pool.submit(() -> inspectNode(client, name, plan, image, managedRelease))).toList();
            for (Future<Result> check : checks) {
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

    /** 单个节点先核对准入条件，再创建临时 Pod。预检失败只影响该节点的报告。 */
    private static Result inspectNode(KubernetesClient client, String name, LonghornPlan plan, String image,
                                      boolean managedRelease) {
        try {
            Node node = client.nodes().withName(name).get();
            // 缺少系统信息、已暂停调度等情形直接返回，不能创建探测 Pod。
            String reason = blocked(node);
            if (reason != null) {
                return new Result(name, false, reason);
            }
            // 只有当前平台发布仍在、节点标记与实际磁盘配置都匹配，才允许保留盘内已有数据。
            boolean existing = managedRelease && LonghornManagedRelease.hasDisk(client, node, plan.diskPath());
            Pod pod = pod(name, plan.diskPath(), image, existing);
            NonNamespaceOperation<Pod, PodList, PodResource> pods = client.pods().inNamespace(PROBE_NS);
            Pod created = pods.resource(pod).create();
            PodResource resource = pods.withName(created.getMetadata().getName());
            try {
                // 按 API 返回的 Pod 身份读取状态，不能复用同名替代 Pod 的结果。
                return awaitProbe(client, name, plan.diskPath(), pod, created, resource);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result(name, false, "预检已中断，请重试");
            } finally {
                // 仅删除本次创建的探测 Pod。删除失败与其他节点访问异常沿用同一失败处理。
                pods.resource(created).delete();
            }
        } catch (Exception e) {
            log.warn("Longhorn 节点 {} 预检失败", name, FailureDiagnostics.diagnostic(e));
            return new Result(name, false, "无法完成预检，请检查节点连接和 kube-system 中创建、读取预检 Pod 的权限");
        }
    }

    private static String mountFailure(KubernetesClient client, Pod created, String diskPath) {
        String uid = created.getMetadata().getUid();
        try {
            EventList events = client.v1().events().inNamespace(PROBE_NS).withField("involvedObject.uid", uid).list();
            // 再按事件中的对象 UID 和挂载路径核对，忽略其他卷的告警。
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

    /** 每轮只接受本次创建的 Pod。挂载异常先查事件，其他错误沿用容器状态及原超时顺序。 */
    private static Result awaitProbe(KubernetesClient client, String name, String diskPath, Pod pod,
                                     Pod created, PodResource resource) throws InterruptedException {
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
            // 镜像拉取失败时直接提示预检镜像，避免将其误报为挂载异常。
            if (status != null && status.getContainerStatuses().stream().anyMatch(c -> c.getState() != null
                    && c.getState().getWaiting() != null
                    && List.of("ErrImagePull", "ImagePullBackOff", "InvalidImageName")
                    .contains(String.valueOf(c.getState().getWaiting().getReason())))) {
                return new Result(name, false, "无法拉取预检镜像 " + pod.getSpec().getContainers().getFirst().getImage()
                        + "，请检查镜像是否已同步及节点的仓库访问权限");
            }
            // 挂载错误可能让容器一直停在 Pending。按本次 Pod UID 过滤旧事件。
            String reason = status == null || !"Running".equals(status.getPhase())
                    ? mountFailure(client, created, diskPath) : null;
            if (reason != null) {
                return new Result(name, false, reason);
            }
            // 脚本失败返回日志，达到 Pod 或本地等待时限则使用统一的超时提示。
            if (status != null && "Failed".equals(status.getPhase())
                    && !"DeadlineExceeded".equals(status.getReason())) {
                return new Result(name, false, resource.getLog().strip());
            }
            if (System.nanoTime() >= deadline || (status != null && "DeadlineExceeded".equals(status.getReason()))) {
                return new Result(name, false, "预检超时，请检查数据盘挂载点和预检镜像拉取情况");
            }
            TimeUnit.SECONDS.sleep(delay);
            delay = Math.min(5, delay * 2);
        }
    }
}
