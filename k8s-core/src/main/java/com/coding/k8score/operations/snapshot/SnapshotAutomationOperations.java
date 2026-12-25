package com.coding.k8score.operations.snapshot;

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
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.dsl.base.PatchContext;
import io.fabric8.kubernetes.client.dsl.base.PatchType;
import java.util.List;
import java.util.Optional;
import io.fabric8.kubernetes.client.dsl.Resource;
import java.util.function.Predicate;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;

/** One bounded Kubernetes step per reconciliation. All writes use the tenant's service account. */
public class SnapshotAutomationOperations {
    private static final String TOKEN = "platform.coding.com/snapshot-run";
    private static final String GROUP = "snapshot.storage.k8s.io";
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

    /** 区分快照已就绪、仍需等待和跳过三种结果。 */
    public enum SnapshotProgress { READY, WAITING, SKIPPED }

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
            throw new IllegalStateException("源 PVC 已更换、删除或未绑定");
        }
        if (live==null) {
            if (run.getSnapshotUid()!=null) {
                throw new IllegalStateException("本次快照已删除");
            }
            if (observeOnly) {
                return SnapshotProgress.WAITING;
            }
            if (run.getSnapshotCursor()==null) {
                run.setSnapshotCursor(SnapshotCreationReceipt.cursor(resources.list(SnapshotCreationReceipt.exactName(run.getSnapshotName()))));
                return SnapshotProgress.WAITING;
            }
            VolumeSnapshotClassDTO snapshotClass = new VolumeSnapshotClassOperations(observer, new VolumeSnapshotClassConverter())
                    .get(plan.getClassName());
            if (snapshotClass == null) {
                throw new IllegalStateException("快照类不存在：" + plan.getClassName());
            }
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
            seal(live,run);
        }
        run.setSnapshotUid(recover(resources.withName(run.getSnapshotName()),live,run,run.getSnapshotUid(),
                run.getSnapshotCursor(),item -> {
                    VolumeSnapshotDTO dto=converter.revert(item);
                    return plan.getPvcName().equals(dto.getSourcePvcName()) && plan.getClassName().equals(dto.getVolumeSnapshotClassName());
                }));
        VolumeSnapshotDTO snap = converter.revert(live);
        if (!plan.getPvcName().equals(snap.getSourcePvcName()) || !plan.getClassName().equals(snap.getVolumeSnapshotClassName())
                || snap.getDeletionTimestamp()!=null) {
            throw new IllegalStateException("快照已变化或正在删除");
        }
        if (snap.getErrorMessage()!=null) {
            throw new IllegalStateException(snap.getErrorMessage());
        }
        return Boolean.TRUE.equals(snap.getReadyToUse()) ? SnapshotProgress.READY : SnapshotProgress.WAITING;
    }

    /** 核对快照恢复验证的进度。 */
    public boolean verify(SnapshotRun run,String image) {
        return verify(run,image,false);
    }

    /** 核对快照恢复验证的进度。 */
    public boolean verify(SnapshotRun run,String image,boolean observeOnly) {
        GenericKubernetesResource source =
                tenant.genericKubernetesResources(SNAPSHOT).inNamespace(namespace).withName(run.getSnapshotName()).get();
        if (!sameUid(source,run.getSnapshotUid()) || source.getMetadata().getDeletionTimestamp()!=null) {
            throw new IllegalStateException("源快照已删除或 UID 改变");
        }
        VolumeSnapshotDTO snap = converter.revert(source);
        if (!Boolean.TRUE.equals(snap.getReadyToUse())) {
            throw new IllegalStateException("源快照未就绪");
        }
        if (snap.getBoundContentName()==null) {
            throw new IllegalStateException("快照尚未绑定内容");
        }
        GenericKubernetesResource content =
                observer.genericKubernetesResources(CONTENT).withName(snap.getBoundContentName()).get();
        if (content==null || !(content.getAdditionalProperties().get("spec") instanceof Map<?,?> spec)
                || !(spec.get("volumeSnapshotRef") instanceof Map<?,?> ref)
                || !run.getSnapshotUid().equals(ref.get("uid")) || !namespace.equals(ref.get("namespace"))
                || !run.getSnapshotName().equals(ref.get("name"))) {
            throw new IllegalStateException("快照内容归属已变更");
        }
        if ("Block".equals(spec.get("sourceVolumeMode"))) {
            throw new IllegalStateException("暂不支持块卷读取验证");
        }
        String name = verificationName(run);
        NonNamespaceOperation<PersistentVolumeClaim, PersistentVolumeClaimList, Resource<PersistentVolumeClaim>> claims =
                tenant.persistentVolumeClaims().inNamespace(namespace);
        PersistentVolumeClaim pvc = claims.withName(name).get();
        if (pvc==null) {
            if (run.getPvcUid()!=null) {
                throw new IllegalStateException("验证 PVC 已删除");
            }
            if (observeOnly) {
                return false;
            }
            if (run.getPvcCursor()==null) {
                run.setPvcCursor(SnapshotCreationReceipt.cursor(claims.list(SnapshotCreationReceipt.exactName(name))));
                return false;
            }
            StorageDriverReadiness.requireSnapshotDriver(observer, run.getStorageClassName(), Objects.toString(spec.get("driver"), null));
            Quantity size = new Quantity(run.getSize());
            if (size.getNumericalAmount().signum()<=0 || (snap.getRestoreSize()!=null
                    && size.getNumericalAmount().compareTo(snap.getRestoreSize())<0)) {
                throw new IllegalStateException("验证卷容量必须大于零且不小于快照大小");
            }
            pvc = claims.resource(new PersistentVolumeClaimBuilder().withMetadata(metadata(run,"PersistentVolumeClaim"))
                    .withNewSpec().withStorageClassName(run.getStorageClassName()).withVolumeMode("Filesystem")
                    .withAccessModes(run.getAccessMode()).withNewDataSource().withApiGroup(GROUP)
                    .withKind("VolumeSnapshot").withName(run.getSnapshotName()).endDataSource()
                    .withNewResources().addToRequests("storage",size).endResources().endSpec().build()).create();
            run.setPvcUid(pvc.getMetadata().getUid());
            seal(pvc,run);
        }
        run.setPvcUid(recover(claims.withName(name),pvc,run,run.getPvcUid(),run.getPvcCursor(),item -> claimMatches(run,item)));
        if (pvc.getMetadata().getDeletionTimestamp()!=null || pvc.getSpec().getDataSource()==null
                || !run.getSnapshotName().equals(pvc.getSpec().getDataSource().getName())) {
            throw new IllegalStateException("验证 PVC 状态或来源已变更");
        }
        // WaitForFirstConsumer storage classes bind only after the reader Pod is scheduled.
        NonNamespaceOperation<Pod, PodList, PodResource> pods = tenant.pods().inNamespace(namespace);
        Pod pod = pods.withName(name).get();
        if (pod==null) {
            if (run.getPodUid()!=null) {
                throw new IllegalStateException("验证 Pod 已删除");
            }
            if (observeOnly) {
                return false;
            }
            if (run.getPodCursor()==null) {
                run.setPodCursor(SnapshotCreationReceipt.cursor(pods.list(SnapshotCreationReceipt.exactName(name))));
                return false;
            }
            pod = pods.resource(readerPod(run,image)).create();
            run.setPodUid(pod.getMetadata().getUid());
            seal(pod,run);
        }
        run.setPodUid(recover(pods.withName(name),pod,run,run.getPodUid(),run.getPodCursor(),item -> readerMatches(run,item)));
        if (pod.getStatus()==null) {
            return false;
        }
        Optional<ContainerStatus> cs =
                pod.getStatus().getContainerStatuses().stream().filter(c -> "reader".equals(c.getName())).findFirst();
        ContainerStateWaiting waiting=cs.map(ContainerStatus::getState).map(ContainerState::getWaiting).orElse(null);
        if (waiting!=null) {
            run.setMessage(shortReason(waiting.getReason(),waiting.getMessage()));
        }
        else {
            pod.getStatus().getConditions().stream().filter(c -> "PodScheduled".equals(c.getType()) && "False".equals(c.getStatus()))
                    .findFirst().ifPresent(c -> run.setMessage(shortReason(c.getReason(),c.getMessage())));
        }
        ContainerStateTerminated exit =
                cs.map(ContainerStatus::getState).map(ContainerState::getTerminated).orElse(null);
        if (exit!=null && !Objects.equals(0,exit.getExitCode())) {
            throw new IllegalStateException("验证容器读取失败，退出码 " + exit.getExitCode() + " " + Objects.toString(exit.getReason(),""));
        }
        if ("Failed".equals(pod.getStatus().getPhase())) {
            throw new IllegalStateException("验证 Pod 失败：" + pod.getStatus().getMessage());
        }
        return exit!=null && Objects.equals(0,exit.getExitCode()) && "Succeeded".equals(pod.getStatus().getPhase());
    }

    private static String shortReason(String reason,String detail) {
        String text=Objects.toString(reason,"")+" "+Objects.toString(detail,"");
        return text.substring(0,Math.min(900,text.length()));
    }

    Pod readerPod(SnapshotRun run,String image) {
        return new PodBuilder().withMetadata(metadata(run,"Pod")).withNewSpec()
                .withRestartPolicy("Never").withAutomountServiceAccountToken(false).withActiveDeadlineSeconds(900L)
                .withNewSecurityContext().withRunAsNonRoot(true).withRunAsUser(65534L)
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewVolume().withName("restored").withNewPersistentVolumeClaim()
                  .withClaimName(verificationName(run)).withReadOnly(true).endPersistentVolumeClaim().endVolume()
                .addNewContainer().withName("reader").withImage(image)
                  .withCommand("sh","-ec","ls -A /restore >/dev/null")
                  .addNewVolumeMount().withName("restored").withMountPath("/restore").withReadOnly(true).endVolumeMount()
                  .withNewSecurityContext().withAllowPrivilegeEscalation(false).withReadOnlyRootFilesystem(true)
                    .withNewCapabilities().addToDrop("ALL").endCapabilities().endSecurityContext()
                  .withNewResources().addToRequests("cpu",new Quantity("5m")).addToRequests("memory",new Quantity("8Mi"))
                    .addToLimits("cpu",new Quantity("100m")).addToLimits("memory",new Quantity("32Mi")).endResources()
                .endContainer().endSpec().build();
    }

    private ObjectMeta metadata(SnapshotRun run,String kind) {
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

    private static boolean readerMatches(SnapshotRun run,Pod pod) {
        PodSpec spec=pod.getSpec();
        if (spec==null || !Boolean.FALSE.equals(spec.getAutomountServiceAccountToken())) {
            return false;
        }
        return spec.getVolumes().stream().anyMatch(v -> "restored".equals(v.getName()) && v.getPersistentVolumeClaim()!=null
                    && verificationName(run).equals(v.getPersistentVolumeClaim().getClaimName()) && Boolean.TRUE.equals(v.getPersistentVolumeClaim().getReadOnly()))
                && spec.getContainers().stream().anyMatch(c -> "reader".equals(c.getName())
                    && List.of("sh","-ec","ls -A /restore >/dev/null").equals(c.getCommand())
                    && c.getVolumeMounts().stream().anyMatch(m -> "restored".equals(m.getName())
                        && "/restore".equals(m.getMountPath()) && Boolean.TRUE.equals(m.getReadOnly())));
    }

    private <T extends HasMetadata> String recover(Resource<T> named,T live,SnapshotRun run,String uid,String cursor,Predicate<T> template) {
        String identity=SnapshotCreationReceipt.resolve(named,live,run,uid,cursor,template);
        if (uid==null && !owned(live,run,null)) {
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
            run.setPodUid(SnapshotCreationReceipt.resolve(pods,pod,run,null,run.getPodCursor(),item -> readerMatches(run,item)));
        }
        if (deleteOwned(pod,run,run.getPodUid())) {
            return false;
        }
        Resource<PersistentVolumeClaim> claims=tenant.persistentVolumeClaims().inNamespace(namespace).withName(name);
        PersistentVolumeClaim pvc=claims.get();
        if (pvc!=null && run.getPvcUid()==null && run.getId().equals(pvc.getMetadata().getLabels().get(TOKEN))) {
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

    /** A manually removed or replaced snapshot cannot count toward the retention minimum. */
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
