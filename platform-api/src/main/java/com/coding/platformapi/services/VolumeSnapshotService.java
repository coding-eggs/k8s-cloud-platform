package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PersistentVolumeClaimDTO;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotClassOptionsDTO;
import com.coding.common.models.k8s.dto.VolumeSnapshotDTO;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.VolumeSnapshotClassClient;
import com.coding.platformapi.models.VolumeSnapshotCapability;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * 卷快照业务层：门控 + 创建校验（spec §5.3）。分层约定见 docs/development/backend-layering.md ——
 * 「哪个快照类能给哪个 PVC 用」是产品判断，放这里；k8s-server 只给集群事实。
 *
 * <p>快照类与存储类都走 UPSTREAM 窄投影：租户读不了完整的集群级对象，而创建快照正是租户的事。
 */
@Service
@RequiredArgsConstructor
public class VolumeSnapshotService {

    static final String UNSUPPORTED = "该 PVC 所在的存储类不支持快照";

    private final K8sClient k8s;
    private final VolumeSnapshotClassClient classClient;
    private final StorageClassService storageClasses;

    /**
     * 检查快照 API、驱动及其实际依赖的组件。保留不可用的选项及原因，供查看历史与清理。
     * <p>⚠️ 探测调用失败就让它抛出去 —— 显示成「不支持」的话，集群一抖入口就消失了。
     */
    public VolumeSnapshotCapability capability(VolumeSnapshotDTO query) {
        VolumeSnapshotClassOptionsDTO options = classClient.options(query.getClusterId());
        List<VolumeSnapshotClassOptionDTO> classes = options.getClasses() == null ? List.of() : options.getClasses();
        String apiIssue = VolumeSnapshotApi.writeIssue(options);
        if (apiIssue != null) {
            List<String> resources = options.getServedResources();
            boolean absent = resources == null || resources.isEmpty();
            return new VolumeSnapshotCapability(false, absent ? VolumeSnapshotCapability.NO_CRD : apiIssue,
                    classes, List.of(), null, !absent && VolumeSnapshotApi.SNAPSHOT.served(resources));
        }
        List<VolumeSnapshotCapability.StorageClassEntry> entries = storageClasses.provisioners(query.getClusterId())
                .stream()
                .map(sc -> {
                    List<String> matches = classes.stream()
                            .filter(c -> sc.getProvisioner() != null && sc.getProvisioner().equals(c.getDriver()))
                            .map(VolumeSnapshotClassOptionDTO::getName).toList();
                    String issue = snapshotProblem(sc);
                    return new VolumeSnapshotCapability.StorageClassEntry(sc.getName(), sc.getProvisioner(),
                            issue == null ? matches : List.of(), issue,
                            issue == null && !matches.isEmpty()
                                    ? ComponentFeatureGuard.mergeWarnings(sc.getWarning(), sc.getSnapshotWarning()) : null);
                })
                .toList();
        if (classes.isEmpty()) {
            return new VolumeSnapshotCapability(false, VolumeSnapshotCapability.NO_CLASS, classes, entries);
        }
        if (entries.stream().noneMatch(sc -> !sc.snapshotClasses().isEmpty())) {
            String driverIssue = entries.stream()
                    .filter(sc -> classes.stream().anyMatch(c -> Objects.equals(c.getDriver(), sc.provisioner())))
                    .map(VolumeSnapshotCapability.StorageClassEntry::unavailableReason)
                    .filter(Objects::nonNull).distinct().collect(Collectors.joining("；"));
            return new VolumeSnapshotCapability(false, driverIssue.isBlank() ? "没有与快照类匹配的存储类，请检查驱动" : driverIssue,
                    classes, entries);
        }
        return new VolumeSnapshotCapability(true, null, classes, entries, ComponentFeatureGuard.mergeWarnings(
                entries.stream().map(VolumeSnapshotCapability.StorageClassEntry::warning).toArray(String[]::new)));
    }

    private static String snapshotProblem(StorageClassProvisionerDTO sc) {
        return sc.getUnavailableReason() != null ? sc.getUnavailableReason() : sc.getSnapshotUnavailableReason();
    }

    /** 核对恢复所需的目标资源及约束。 */
    static void requireRestoreTarget(List<StorageClassProvisionerDTO> rows, String name, VolumeSnapshotDTO snapshot,
                                     VolumeSnapshotClassOptionsDTO options) {
        // 先确认目标存储类可用，未指定名称时按集群默认类解析。
        StorageClassProvisionerDTO target = StorageClassService.requireClass(rows, name, "从快照恢复");
        if (target == null) {
            throw invalid("请选择与快照驱动匹配的存储类");
        }
        if (snapshotProblem(target) != null) {
            // 优先报告存储类本身的不可用原因，其次报告快照能力问题。
            throw invalid(snapshotProblem(target));
        }
        // 确认集群的快照 API 允许写入，再从快照类中查找来源驱动。
        VolumeSnapshotApi.requireWrite(options);
        List<VolumeSnapshotClassOptionDTO> classes =
                options.getClasses() == null ? List.<VolumeSnapshotClassOptionDTO>of() : options.getClasses();
        // 恢复时按快照类查来源驱动，再与目标存储类的 provisioner 比较。快照类缺失时无法验证兼容性。
        String driver = classes.stream()
                .filter(c -> Objects.equals(c.getName(), snapshot.getVolumeSnapshotClassName()))
                .map(VolumeSnapshotClassOptionDTO::getDriver).filter(Objects::nonNull)
                .findFirst().orElseThrow(() -> invalid("无法确认快照来源驱动，请检查快照类是否存在"));
        if (!driver.equals(target.getProvisioner())) {
            throw invalid("存储类 " + target.getName() + " 的驱动是 " + target.getProvisioner()
                    + "，快照来自驱动 " + driver + "，只能恢复到同一驱动的存储类。");
        }
    }

    void requireVerification(String clusterId, String name, VolumeSnapshotDTO snapshot) {
        // 同时读取目标存储类和当前快照类，按来源与目标的驱动校验恢复兼容性。
        requireRestoreTarget(storageClasses.provisioners(clusterId), name, snapshot, classClient.options(clusterId));
    }

    /** 列出卷快照。 */
    public List<VolumeSnapshotDTO> list(VolumeSnapshotDTO query) {
        VolumeSnapshotApi.SNAPSHOT.require(classClient.discovery(query.getClusterId()));
        return k8s.list(query);
    }

    /**
     * 查询卷快照。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public VolumeSnapshotDTO get(String name, String tenantId, String clusterId, String namespace) {
        VolumeSnapshotApi.SNAPSHOT.require(classClient.discovery(clusterId));
        return k8s.get(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 查询卷快照 YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        VolumeSnapshotApi.SNAPSHOT.require(classClient.discovery(clusterId));
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 创建。三条校验在下发前做完：PVC 存在且已绑定、存储类有匹配的快照类、快照类能唯一确定。
     * <p>解析出的类名写进 spec，不依赖集群默认值 —— 详情页和审计都能看到实际用了哪个类。
     */
    public VolumeSnapshotDTO create(VolumeSnapshotDTO body) {
        String pvcName = body.getSourcePvcName();
        if (pvcName == null || pvcName.isBlank()) {
            throw invalid("没选来源 PVC。");
        }
        PersistentVolumeClaimDTO query = new PersistentVolumeClaimDTO();
        query.setName(pvcName);
        query.setTenantId(body.getTenantId());
        query.setClusterId(body.getClusterId());
        query.setNamespace(body.getNamespace());
        PersistentVolumeClaimDTO pvc = k8s.get(query);
        if (pvc == null) {
            throw invalid("PVC 不存在：" + pvcName);
        }
        if (!"Bound".equals(pvc.getPhase())) {
            throw invalid("PVC " + pvcName + " 未绑定（当前 " + pvc.getPhase() + "），还没有数据可快照。");
        }
        body.setVolumeSnapshotClassName(resolveClassFor(pvc, body.getVolumeSnapshotClassName(), body.getClusterId()));
        return k8s.create(body);
    }

    /**
     * 确定给这个 PVC 用哪个快照类：指定了就校验 driver；没指定就取该驱动的默认类，再不行取唯一匹配，
     * 都不成立就要求用户选。存储类读不到 provisioner（没写存储类 / 静态盘）一律按不支持处理。
     */
    String resolveClassFor(PersistentVolumeClaimDTO pvc, String requestedClass, String clusterId) {
        String scName = pvc.getStorageClassName();
        if (scName == null || scName.isBlank()) {
            throw invalid(UNSUPPORTED + "（这个 PVC 没写存储类）。");
        }
        StorageClassProvisionerDTO storageClass = storageClasses.provisioners(clusterId).stream()
                .filter(sc -> scName.equals(sc.getName()))
                .findFirst()
                .orElse(null);
        if (storageClass == null || storageClass.getProvisioner() == null) {
            throw invalid(UNSUPPORTED + "（存储类 " + scName + " 不存在或没有 provisioner）。");
        }
        if (snapshotProblem(storageClass) != null) {
            // 存储类或其快照能力不可用时先返回具体原因，停止后续快照类匹配。
            throw invalid(snapshotProblem(storageClass));
        }
        String provisioner = storageClass.getProvisioner();
        // 由集群实际提供的快照类确定候选范围，后续按源卷驱动筛选。
        VolumeSnapshotClassOptionsDTO options = classClient.options(clusterId);
        VolumeSnapshotApi.requireWrite(options);
        List<VolumeSnapshotClassOptionDTO> all = options.getClasses() == null ? List.of() : options.getClasses();
        if (requestedClass != null && !requestedClass.isBlank()) {
            VolumeSnapshotClassOptionDTO chosen = all.stream()
                    .filter(c -> requestedClass.equals(c.getName()))
                    .findFirst()
                    .orElseThrow(() -> invalid("快照类不存在：" + requestedClass));
            if (!provisioner.equals(chosen.getDriver())) {
                throw invalid(UNSUPPORTED + "（快照类 " + requestedClass + " 的驱动是 " + chosen.getDriver()
                        + "，存储类 " + scName + " 的是 " + provisioner + "）。");
            }
            return requestedClass;
        }
        List<VolumeSnapshotClassOptionDTO> matching = all.stream()
                .filter(c -> provisioner.equals(c.getDriver()))
                .toList();
        if (matching.isEmpty()) {
            throw invalid(UNSUPPORTED + "（没有驱动为 " + provisioner + " 的快照类）。");
        }
        List<VolumeSnapshotClassOptionDTO> defaults = matching.stream()
                .filter(c -> Boolean.TRUE.equals(c.getIsDefault()))
                .toList();
        if (defaults.size() == 1) {
            return defaults.get(0).getName();
        }
        if (matching.size() == 1) {
            return matching.get(0).getName();
        }
        throw invalid("存储类 " + scName + " 有多个可用的快照类，请选择快照类。");
    }

    /**
     * 删除卷快照。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void delete(String name, String tenantId, String clusterId, String namespace) {
        VolumeSnapshotApi.SNAPSHOT.require(classClient.discovery(clusterId));
        k8s.delete(dto(name, tenantId, clusterId, namespace));
    }

    private static CloudPlatformException invalid(String msg) {
        return new CloudPlatformException(EnumResponseType.VOLUME_SNAPSHOT_INVALID, msg);
    }

    private static VolumeSnapshotDTO dto(String name, String tenantId, String clusterId, String namespace) {
        VolumeSnapshotDTO d = new VolumeSnapshotDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }
}
