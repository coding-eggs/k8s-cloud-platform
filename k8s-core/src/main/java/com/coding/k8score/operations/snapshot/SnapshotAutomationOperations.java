package com.coding.k8score.operations.snapshot;

import com.coding.common.models.k8s.SnapshotRunMessages;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotDTO;
import com.coding.data.models.k8s.SnapshotPlan;
import com.coding.data.models.k8s.SnapshotRun;
import com.coding.k8score.converter.impl.snapshot.VolumeSnapshotConverter;
import com.coding.k8score.converter.impl.snapshot.VolumeSnapshotClassConverter;
import com.coding.k8score.operations.core.StorageDriverReadiness;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.PodResource;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Predicate;

/** 逐轮推进计划快照和临时恢复验证，按任务保存的资源身份执行清理。 */
public class SnapshotAutomationOperations {
    private static final String TOKEN = "platform.coding.com/snapshot-run";
    private static final String GROUP = "snapshot.storage.k8s.io";
    private static final List<String> READER_COMMAND = List.of("sh", "-ec", "ls -A /restore >/dev/null");
    private static final CustomResourceDefinitionContext SNAPSHOT = crd("VolumeSnapshot","volumesnapshots","Namespaced");
    private static final CustomResourceDefinitionContext CONTENT = crd("VolumeSnapshotContent","volumesnapshotcontents","Cluster");
    private final KubernetesClient tenant;
    private final KubernetesClient observer;
    private final String namespace;
    private final VolumeSnapshotConverter converter = new VolumeSnapshotConverter();

    public SnapshotAutomationOperations(KubernetesClient tenant, KubernetesClient observer, String namespace) {
        this.tenant=tenant;
        this.observer=observer;
        this.namespace=namespace;
    }

    private static CustomResourceDefinitionContext crd(String kind,String plural,String scope) {
        return new CustomResourceDefinitionContext.Builder().withGroup(GROUP).withVersion("v1")
                .withKind(kind).withPlural(plural).withScope(scope).build();
    }

    /** 快照调度器依据本轮结果决定结束任务、继续等待或跳过。 */
    public enum SnapshotProgress {
        /** 创建任务已确认快照可用，或验证任务已完成恢复检查。 */
        READY,
        /** 创建或验证尚未完成，由调度器结合等待时限决定是否继续。 */
        WAITING,
        /** 快照尚未创建且没有已记录的 UID，计划已暂停或本次触发早于计划的跳过截止时间。 */
        SKIPPED
    }

    /** 推进快照创建并返回当前进度。 */
    public SnapshotProgress snapshot(SnapshotRun run, SnapshotPlan plan) {
        return snapshot(run,plan,false);
    }

    /** 推进快照创建并返回当前进度。 */
    public SnapshotProgress snapshot(SnapshotRun run,SnapshotPlan plan,boolean observeOnly) {
        NonNamespaceOperation<GenericKubernetesResource,
                GenericKubernetesResourceList, Resource<GenericKubernetesResource>> resources =
                tenant.genericKubernetesResources(SNAPSHOT).inNamespace(namespace);
        GenericKubernetesResource live = resources.withName(run.getSnapshotName()).get();
        if (live==null && run.getSnapshotUid()==null && (plan.isPaused() || run.getDueAt()<plan.getSkipBefore())) {
            return SnapshotProgress.SKIPPED;
        }
        PersistentVolumeClaim pvc =
                tenant.persistentVolumeClaims().inNamespace(namespace).withName(plan.getPvcName()).get();
        if (!sameUid(pvc,plan.getPvcUid()) || pvc.getMetadata().getDeletionTimestamp()!=null ||
                pvc.getStatus()==null || !"Bound".equals(pvc.getStatus().getPhase())) {
            throw new IllegalStateException(SnapshotRunMessages.SOURCE_PVC_UNAVAILABLE);
        }
        if (live==null) {
            if (run.getSnapshotUid()!=null) {
                throw new IllegalStateException(SnapshotRunMessages.SNAPSHOT_DELETED);
            }
            if (observeOnly) {
                return SnapshotProgress.WAITING;
            }
            if (run.getSnapshotCursor()==null) {
                // 创建前先记录同名资源空列表的版本，下一轮才能创建或据此核实丢失的创建响应。
                run.setSnapshotCursor(SnapshotCreationReceipt.cursor(resources.list(SnapshotCreationReceipt.exactName(run.getSnapshotName()))));
                return SnapshotProgress.WAITING;
            }
            VolumeSnapshotClassDTO snapshotClass = new VolumeSnapshotClassOperations(observer, new VolumeSnapshotClassConverter())
                    .get(plan.getClassName());
            if (snapshotClass == null) {
                throw new IllegalStateException(SnapshotRunMessages.CLASS_MISSING);
            }
            // 核对源 PVC 所用存储类与快照类的驱动，检查通过后才发起创建。
            StorageDriverReadiness.requireSnapshotDriver(observer,
                    pvc.getSpec() == null ? null : pvc.getSpec().getStorageClassName(), snapshotClass.getDriver());
            VolumeSnapshotDTO spec = new VolumeSnapshotDTO();
            spec.setName(run.getSnapshotName());
            spec.setNamespace(namespace);
            spec.setSourcePvcName(plan.getPvcName());
            spec.setVolumeSnapshotClassName(plan.getClassName());
            spec.setLabels(labels(run,"VolumeSnapshot",run.getSnapshotName()));
            live = resources.resource(converter.convert(spec)).create();
            run.setSnapshotUid(live.getMetadata().getUid());
            // 取得新快照 UID 后按该 UID 写入归属凭据，防止标记同名替换对象。
            seal(live,run);
        }
        // 已有快照需要核实原 UID 或创建回执，恢复时还会用源卷和快照类校验模板。
        run.setSnapshotUid(recover(resources.withName(run.getSnapshotName()),live,run,run.getSnapshotUid(),
                run.getSnapshotCursor(),item -> {
                    VolumeSnapshotDTO dto=converter.revert(item);
                    return plan.getPvcName().equals(dto.getSourcePvcName()) && plan.getClassName().equals(dto.getVolumeSnapshotClassName());
                }));
        VolumeSnapshotDTO snap = converter.revert(live);
        if (!plan.getPvcName().equals(snap.getSourcePvcName()) || !plan.getClassName().equals(snap.getVolumeSnapshotClassName())
                || snap.getDeletionTimestamp()!=null) {
            throw new IllegalStateException(SnapshotRunMessages.SNAPSHOT_CHANGED);
        }
        if (snap.getErrorMessage()!=null) {
            // 驱动返回的原文可能包含存储后端细节，运行记录和通知只使用平台提示。
            throw new IllegalStateException(SnapshotRunMessages.DRIVER_FAILED);
        }
        return Boolean.TRUE.equals(snap.getReadyToUse()) ? SnapshotProgress.READY : SnapshotProgress.WAITING;
    }

    /** 使用正常调度模式推进一次恢复验证，允许创建所需的临时资源。 */
    public boolean verify(SnapshotRun run, String image) {
        return verify(run, image, false);
    }

    /**
     * 推进一次文件系统快照读取验证。临时资源的创建版本和 UID 由调度方随本轮进度提交。
     *
     * @param run 当前验证任务
     * @param image 读取容器使用的镜像
     * @param observeOnly 超时后的最后一次观察，此时不再创建 PVC 或 Pod
     * @return 读取成功返回 true，尚未完成返回 false
     * @throws IllegalStateException 源快照、验证资源或读取结果不符合要求
     */
    public boolean verify(SnapshotRun run, String image, boolean observeOnly) {
        // 每轮重新核对源快照及绑定内容，防止把同名重建的快照当成本次来源。
        VerificationSource source = validateSourceSnapshot(run);
        String name = verificationName(run);
        // 空列表版本必须先随本轮任务提交，下轮才能创建临时卷。
        if (!prepareVerificationPvc(run, name, source, observeOnly)) {
            return false;
        }
        // WaitForFirstConsumer 需要先有消费者，Pending 卷也要继续准备读取 Pod。
        Pod pod = prepareReaderPod(run, name, image, observeOnly);
        if (pod == null) {
            return false;
        }
        // 资源身份确认后，再根据实际挂载、读取命令和容器退出状态判断结果。
        return evaluateReaderStatus(run, pod);
    }

    /**
     * 创建临时卷时需要核对的源快照信息。
     *
     * @param driver 快照内容声明的 CSI 驱动
     * @param restoreSize 快照报告的恢复容量下限，单位为字节，驱动可能未提供
     */
    private record VerificationSource(String driver, BigDecimal restoreSize) {
    }

    /** 使用租户凭据读取空间内的快照，用观察端核对集群级快照内容的反向引用。 */
    private VerificationSource validateSourceSnapshot(SnapshotRun run) {
        GenericKubernetesResource source =
                tenant.genericKubernetesResources(SNAPSHOT).inNamespace(namespace).withName(run.getSnapshotName()).get();
        if (!sameUid(source, run.getSnapshotUid()) || source.getMetadata().getDeletionTimestamp() != null) {
            throw new IllegalStateException(SnapshotRunMessages.INVALID_SOURCE);
        }
        VolumeSnapshotDTO snapshot = converter.revert(source);
        if (!Boolean.TRUE.equals(snapshot.getReadyToUse())) {
            throw new IllegalStateException(SnapshotRunMessages.NOT_READY);
        }
        if (snapshot.getBoundContentName() == null) {
            throw new IllegalStateException(SnapshotRunMessages.NOT_BOUND);
        }
        // 内容对象须同时绑定原快照的 UID、命名空间和名称。
        GenericKubernetesResource content =
                observer.genericKubernetesResources(CONTENT).withName(snapshot.getBoundContentName()).get();
        if (content == null || !(content.getAdditionalProperties().get("spec") instanceof Map<?, ?> spec)
                || !(spec.get("volumeSnapshotRef") instanceof Map<?, ?> ref)
                || !run.getSnapshotUid().equals(ref.get("uid")) || !namespace.equals(ref.get("namespace"))
                || !run.getSnapshotName().equals(ref.get("name"))) {
            throw new IllegalStateException(SnapshotRunMessages.CONTENT_CHANGED);
        }
        if ("Block".equals(spec.get("sourceVolumeMode"))) {
            throw new IllegalStateException(SnapshotRunMessages.BLOCK_VOLUME);
        }
        return new VerificationSource(Objects.toString(spec.get("driver"), null), snapshot.getRestoreSize());
    }

    /** 返回 true 表示可以准备读取 Pod，不要求验证卷已经绑定。 */
    private boolean prepareVerificationPvc(SnapshotRun run, String name, VerificationSource source, boolean observeOnly) {
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> claims =
                tenant.persistentVolumeClaims().inNamespace(namespace);
        PersistentVolumeClaim pvc = claims.withName(name).get();
        if (pvc == null) {
            if (run.getPvcUid() != null) {
                throw new IllegalStateException(SnapshotRunMessages.PVC_DELETED);
            }
            if (observeOnly) {
                return false;
            }
            if (run.getPvcCursor() == null) {
                // 创建响应丢失时，以这次空列表的版本为起点核实首个创建事件。
                run.setPvcCursor(SnapshotCreationReceipt.cursor(claims.list(SnapshotCreationReceipt.exactName(name))));
                return false;
            }
            // 仅新建时检查存储驱动和请求容量，已有 PVC 继续按原 UID 或创建回执恢复。
            StorageDriverReadiness.requireSnapshotDriver(observer, run.getStorageClassName(), source.driver());
            Quantity size = new Quantity(run.getSize());
            BigDecimal bytes = size.getNumericalAmount();
            if (bytes.signum() <= 0 || (source.restoreSize() != null && bytes.compareTo(source.restoreSize()) < 0)) {
                throw new IllegalStateException(SnapshotRunMessages.INVALID_SIZE);
            }
            pvc = claims.resource(new PersistentVolumeClaimBuilder().withMetadata(metadata(run, "PersistentVolumeClaim"))
                    .withNewSpec().withStorageClassName(run.getStorageClassName()).withVolumeMode("Filesystem")
                    .withAccessModes(run.getAccessMode()).withNewDataSource().withApiGroup(GROUP)
                    .withKind("VolumeSnapshot").withName(run.getSnapshotName()).endDataSource()
                    .withNewResources().addToRequests("storage", size).endResources().endSpec().build()).create();
            run.setPvcUid(pvc.getMetadata().getUid());
            // UID 先写入任务，再补资源归属证明，补写失败时仍能按已知 UID 核对。
            seal(pvc, run);
        }
        // 先确认资源归属，避免把同名替换卷的状态或 UID 记到本任务。
        run.setPvcUid(recover(claims.withName(name), pvc, run, run.getPvcUid(), run.getPvcCursor(),
                item -> claimMatches(run, item)));
        if (pvc.getMetadata().getDeletionTimestamp() != null || pvc.getSpec() == null
                || pvc.getSpec().getDataSource() == null || !run.getSnapshotName().equals(pvc.getSpec().getDataSource().getName())) {
            throw new IllegalStateException(SnapshotRunMessages.PVC_CHANGED);
        }
        // Lost 表示绑定已丢失，不能再交给读取 Pod。新建卷尚无状态时仍允许继续。
        if (pvc.getStatus() != null && "Lost".equals(pvc.getStatus().getPhase())) {
            throw new IllegalStateException(SnapshotRunMessages.PVC_LOST);
        }
        return true;
    }

    /** 创建或找回本任务的读取 Pod，等待下一轮创建时返回 null。 */
    private Pod prepareReaderPod(SnapshotRun run, String name, String image, boolean observeOnly) {
        NonNamespaceOperation<Pod, PodList, PodResource> pods = tenant.pods().inNamespace(namespace);
        Pod pod = pods.withName(name).get();
        if (pod == null) {
            if (run.getPodUid() != null) {
                throw new IllegalStateException(SnapshotRunMessages.POD_DELETED);
            }
            if (observeOnly) {
                return null;
            }
            if (run.getPodCursor() == null) {
                // Pod 和 PVC 使用各自的创建前版本，不跨资源复用回执。
                run.setPodCursor(SnapshotCreationReceipt.cursor(pods.list(SnapshotCreationReceipt.exactName(name))));
                return null;
            }
            // 只读挂载本次恢复卷，实际读取命令由固定的 reader 模板提供。
            pod = pods.resource(readerPod(run, image)).create();
            run.setPodUid(pod.getMetadata().getUid());
            // 用集群返回的 Pod UID 写入本次验证的归属证明，后续清理按该身份核对。
            seal(pod, run);
        }
        // 创建响应丢失时必须能从原始事件和当前规格确认身份。
        run.setPodUid(recover(pods.withName(name), pod, run, run.getPodUid(), run.getPodCursor(),
                item -> readerMatches(run, item)));
        return pod;
    }

    /** 同时核对 reader 退出码、Pod 终态和实际执行规格，避免仅凭成功状态误判。 */
    private boolean evaluateReaderStatus(SnapshotRun run, Pod pod) {
        PodStatus status = pod.getStatus();
        if (status == null) {
            return false;
        }
        // 只认 reader 的状态，其他容器成功不能替代对恢复目录的读取。
        Optional<ContainerState> reader = status.getContainerStatuses().stream()
                .filter(container -> "reader".equals(container.getName())).findFirst().map(ContainerStatus::getState);
        ContainerStateWaiting waiting = reader.map(ContainerState::getWaiting).orElse(null);
        if (waiting != null) {
            // 上游 message 可能包含仓库地址等诊断信息，只按已知原因选择固定文案。
            run.setMessage(switch (Objects.toString(waiting.getReason(), "")) {
                case "ErrImagePull", "ImagePullBackOff", "InvalidImageName" -> SnapshotRunMessages.IMAGE_PENDING;
                default -> SnapshotRunMessages.READER_PENDING;
            });
        } else if (status.getConditions().stream().anyMatch(condition ->
                "PodScheduled".equals(condition.getType()) && "False".equals(condition.getStatus()))) {
            run.setMessage(SnapshotRunMessages.POD_PENDING);
        }
        ContainerStateTerminated exit = reader.map(ContainerState::getTerminated).orElse(null);
        if (exit != null && !Objects.equals(0, exit.getExitCode())) {
            throw new IllegalStateException(SnapshotRunMessages.readerFailure(exit.getExitCode()));
        }
        if ("Failed".equals(status.getPhase())) {
            throw new IllegalStateException(SnapshotRunMessages.POD_FAILED);
        }
        if (exit == null || !"Succeeded".equals(status.getPhase())) {
            return false;
        }
        // 已有 UID 的正常路径不回放创建事件，成功前仍需核对实际挂载和命令。
        if (!readerMatches(run, pod)) {
            throw new IllegalStateException(SnapshotRunMessages.READER_CHANGED);
        }
        return true;
    }

    /** 以非特权用户只读挂载恢复卷，限制执行时间并禁止自动挂载服务账号令牌。 */
    Pod readerPod(SnapshotRun run,String image) {
        return new PodBuilder().withMetadata(metadata(run,"Pod")).withNewSpec()
                .withRestartPolicy("Never").withAutomountServiceAccountToken(false).withActiveDeadlineSeconds(900L)
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(65534L)
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewVolume().withName("restored").withNewPersistentVolumeClaim()
                  .withClaimName(verificationName(run)).withReadOnly(true).endPersistentVolumeClaim().endVolume()
                .addNewContainer().withName("reader").withImage(image)
                  .withCommand(READER_COMMAND)
                  .addNewVolumeMount().withName("restored").withMountPath("/restore").withReadOnly(true).endVolumeMount()
                  .withNewSecurityContext().withAllowPrivilegeEscalation(false).withReadOnlyRootFilesystem(true)
                    .withNewCapabilities().addToDrop("ALL").endCapabilities().endSecurityContext()
                  .withNewResources().addToRequests("cpu",new Quantity("5m")).addToRequests("memory",new Quantity("8Mi"))
                    .addToLimits("cpu",new Quantity("100m")).addToLimits("memory",new Quantity("32Mi")).endResources()
                .endContainer().endSpec().build();
    }

    private ObjectMeta metadata(SnapshotRun run,String kind) {
        // 验证卷和读取 Pod 共用任务派生名，创建意图按各自的资源类型分别生成。
        return new ObjectMetaBuilder().withNamespace(namespace).withName(verificationName(run))
                .withLabels(labels(run,kind,verificationName(run))).build();
    }

    private static Map<String,String> labels(SnapshotRun run,String kind,String name) {
        return Map.of(TOKEN,run.getId(),SnapshotCreationReceipt.INTENT,SnapshotCreationReceipt.intent(run,kind,name));
    }

    private static boolean claimMatches(SnapshotRun run,PersistentVolumeClaim pvc) {
        PersistentVolumeClaimSpec spec=pvc.getSpec();
        if (spec==null || spec.getDataSource()==null || spec.getResources()==null) {
            return false;
        }
        Quantity storage=spec.getResources().getRequests().get("storage");
        return "VolumeSnapshot".equals(spec.getDataSource().getKind()) && GROUP.equals(spec.getDataSource().getApiGroup())
                && run.getSnapshotName().equals(spec.getDataSource().getName()) && run.getStorageClassName().equals(spec.getStorageClassName())
                && spec.getAccessModes().equals(List.of(run.getAccessMode())) && "Filesystem".equals(spec.getVolumeMode())
                && storage!=null && storage.getNumericalAmount().compareTo(new Quantity(run.getSize()).getNumericalAmount())==0;
    }

    /** 创建回执恢复和最终成功判断共用，挂载必须指向本次恢复卷的根目录。 */
    private static boolean readerMatches(SnapshotRun run, Pod pod) {
        PodSpec spec = pod.getSpec();
        if (spec == null || !Boolean.FALSE.equals(spec.getAutomountServiceAccountToken())) {
            return false;
        }
        // 卷声明和 reader 的挂载点都必须只读，并通过同一个卷名关联。
        boolean restored = spec.getVolumes().stream().anyMatch(volume -> "restored".equals(volume.getName())
                && volume.getPersistentVolumeClaim() != null
                && verificationName(run).equals(volume.getPersistentVolumeClaim().getClaimName())
                && Boolean.TRUE.equals(volume.getPersistentVolumeClaim().getReadOnly()));
        if (!restored) {
            return false;
        }
        return spec.getContainers().stream().anyMatch(container -> "reader".equals(container.getName())
                && READER_COMMAND.equals(container.getCommand())
                && container.getVolumeMounts().stream().anyMatch(mount -> "restored".equals(mount.getName())
                        && "/restore".equals(mount.getMountPath()) && Boolean.TRUE.equals(mount.getReadOnly())
                        && Objects.toString(mount.getSubPath(), "").isEmpty()
                        && Objects.toString(mount.getSubPathExpr(), "").isEmpty()));
    }

    private <T extends HasMetadata> String recover(Resource<T> named,T live,SnapshotRun run,String uid,String cursor,Predicate<T> template) {
        // 先按已记录的 UID 或创建回执核实资源身份，不能仅凭任务标签确认归属。
        String identity=SnapshotCreationReceipt.resolve(named,live,run,uid,cursor,template);
        if (uid==null && !owned(live,run,null)) {
            // 恢复丢失的创建响应后，只有尚未写入有效归属证明的对象才需要补写。
            seal(live,run);
        }
        return identity;
    }

    private static String verificationName(SnapshotRun run) { return "sv-"+run.getId(); }

    /** 清理快照任务关联资源。 */
    public boolean cleanup(SnapshotRun run) {
        String name = verificationName(run);
        PodResource pods=tenant.pods().inNamespace(namespace).withName(name);
        Pod pod=pods.get();
        if (pod!=null && run.getPodUid()==null && run.getId().equals(pod.getMetadata().getLabels().get(TOKEN))) {
            // 丢失创建结果时，须结合 Pod 自己的游标和读取模板重新核实 UID。
            run.setPodUid(SnapshotCreationReceipt.resolve(pods,pod,run,null,run.getPodCursor(),item -> readerMatches(run,item)));
        }
        // 当前验证 Pod 仍在删除过程中时，留待下次清理再处理其挂载的卷。
        if (deleteOwned(pod,run,run.getPodUid())) {
            return false;
        }
        Resource<PersistentVolumeClaim> claims=tenant.persistentVolumeClaims().inNamespace(namespace).withName(name);
        PersistentVolumeClaim pvc=claims.get();
        if (pvc!=null && run.getPvcUid()==null && run.getId().equals(pvc.getMetadata().getLabels().get(TOKEN))) {
            // 验证卷使用自己的创建前游标和卷申请模板核实身份，不能复用 Pod 回执。
            run.setPvcUid(SnapshotCreationReceipt.resolve(claims,pvc,run,null,run.getPvcCursor(),item -> claimMatches(run,item)));
        }
        return !deleteOwned(pvc,run,run.getPvcUid());
    }

    /** 按保留规则清理历史快照。 */
    public boolean prune(SnapshotRun run) {
        if (run.getSnapshotUid()==null) {
            throw new IllegalStateException("缺少快照 UID，不能轮转");
        }
        GenericKubernetesResource snap =
                tenant.genericKubernetesResources(SNAPSHOT).inNamespace(namespace).withName(run.getSnapshotName()).get();
        return !deleteOwned(snap,run,run.getSnapshotUid());
    }

    /** 只有仍属于当前任务且已就绪的快照才计入保留数量，已删除或被替换的对象不计入。 */
    public boolean isRetainedReady(SnapshotRun run) {
        GenericKubernetesResource snap=tenant.genericKubernetesResources(SNAPSHOT).inNamespace(namespace).withName(run.getSnapshotName()).get();
        return run.getSnapshotUid()!=null && owned(snap,run,run.getSnapshotUid())
                && snap.getMetadata().getDeletionTimestamp()==null && Boolean.TRUE.equals(converter.revert(snap).getReadyToUse());
    }

    private boolean deleteOwned(HasMetadata live,SnapshotRun run,String uid) {
        if (live==null) {
            return false;
        }
        if (!owned(live,run,uid)) {
            if (sameUid(live,uid) || (uid==null && run.getId().equals(live.getMetadata().getLabels().get(TOKEN)))) {
                throw uncertain(live);
            }
            return false;
        }
        if (live.getMetadata().getDeletionTimestamp()==null) {
            String rv = live.getMetadata().getResourceVersion();
            if (rv==null || rv.isBlank()) {
                throw new IllegalStateException("缺少资源版本，无法安全删除");
            }
            tenant.resource(live).lockResourceVersion(rv).delete();
        }
        return true;
    }

    static boolean sameUid(HasMetadata live,String uid) {
        return uid!=null && live!=null && live.getMetadata()!=null && uid.equals(live.getMetadata().getUid());
    }

    static boolean owned(HasMetadata live,SnapshotRun run,String uid) {
        if (live==null || live.getMetadata()==null || live.getMetadata().getUid()==null
                || !Objects.equals(run.getId(),live.getMetadata().getLabels().get(TOKEN))) {
            return false;
        }
        if (uid!=null) {
            return sameUid(live,uid);
        }
        return signature(run,live.getMetadata().getUid()).equals(live.getMetadata().getLabels().get(PROOF));
    }

    private static final String PROOF = "platform.coding.com/snapshot-proof";

    static String signature(SnapshotRun run,String uid) {
        try {
            Mac mac=Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(run.getOwnerToken().getBytes(StandardCharsets.UTF_8),"HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal(uid.getBytes(StandardCharsets.UTF_8)),0,24);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("无法签署资源 UID",e);
        }
    }

    private void seal(HasMetadata live,SnapshotRun run) {
        String uid=live.getMetadata().getUid();
        if (uid==null || !uid.matches("[A-Za-z0-9-]+")) {
            throw new IllegalStateException("集群未返回有效资源 UID");
        }
        String patch="""
                [{"op":"test","path":"/metadata/uid","value":"%s"},
                 {"op":"add","path":"/metadata/labels/platform.coding.com~1snapshot-proof","value":"%s"}]
                """.formatted(uid,signature(run,uid));
        tenant.resource(live).patch(PatchContext.of(PatchType.JSON),patch);
    }

    /** 无法核实目标资源身份时中止当前操作的异常。 */
    public static final class UnprovenIdentity extends IllegalStateException {
        public UnprovenIdentity(String detail) { super(detail); }
    }

    private static UnprovenIdentity uncertain(HasMetadata live) {
        return new UnprovenIdentity("需运维核对 "+live.getKind()+" "+live.getMetadata().getNamespace()+"/"
                +live.getMetadata().getName()+" (UID "+live.getMetadata().getUid()+")；无法确认创建回执及身份，已保留资源");
    }
}
