package com.coding.platformapi.services;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.StorageClassProvisionerDTO;
import com.coding.common.models.pipeline.PipelineCacheStatusDTO;
import com.coding.common.models.pipeline.TektonSchedulingDTO;
import com.coding.platformapi.k8s.K8sPipelineClient;
import com.coding.platformapi.models.ComponentFlagDTO;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * CI 能不能用 —— **整块可用性的唯一判据**（spec §9「capability 门控」）。
 *
 * <p>两个前提缺一不可：
 * <ol>
 *   <li><b>集群装了 Tekton</b> —— 没有 {@code tekton.dev} 就没有 {@code PipelineRun} 这个资源类型。
 *       判据来自 {@link ClusterComponentService#flags} 的 {@code ci}（S1.2 收口后与组件 tab /
 *       网格 / 网络 / HPA <b>同一份派生实现</b>；收口前读 {@link ClusterCapabilityService#hasTekton}）。</li>
 *   <li><b>默认 StorageClass 能动态供应卷</b>。平台为新运行创建一块具名工作区 PVC，
 *       不指定存储类。断点重试复用旧卷，不要求当前默认类可用。</li>
 * </ol>
 *
 * <p>⚠️ 门控的意义是**整块不可用而不是报 500**：前端拿这个结果把「运行」按下去并说明原因
 * （部署后待验清单第一条）。所以它回的是「能不能用 + 为什么不能」，不是一个布尔。
 *
 * <p>⚠️ <b>这里探的只是「有没有」；集群侧还有两类**探不到**的前提</b>（Tekton 的
 * {@code coschedule} 是否为 {@code pipelineruns}、配额要求的默认容器资源）——
 * 它们在纳管集群时由人核对，清单见 {@code docs/development/cluster-prerequisites.md}。
 * 缺了不会让整块 CI 不可用，而是让**构建缓存失效**或让运行一秒内失败且没有日志。
 *
 * <p>Tekton 读组件旗标，StorageClass 活探测走租户可读的窄投影。
 */
@Slf4j
@Service
public class PipelineCapabilityService {

    /** Local PV 这类不能动态供应的 provisioner 的固定名字 */
    private static final String NO_PROVISIONER = "kubernetes.io/no-provisioner";

    private final ClusterComponentService componentService;
    private final K8sPipelineClient k8s;
    private final StorageClassService storageClasses;

    public PipelineCapabilityService(ClusterComponentService componentService, K8sPipelineClient k8s,
                                     StorageClassService storageClasses) {
        this.componentService = componentService;
        this.k8s = k8s;
        this.storageClasses = storageClasses;
    }

    /**
     * 检查集群的流水线运行能力，可按命名空间附带构建缓存状态。
     *
     * <p>运行能力取决于 Tekton 和工作区，缓存状态查询失败不影响可用性判断。
     *
     * @param clusterId 用于检查 Tekton 和工作区可用性的集群标识
     * @param tenantId 查询命名空间构建缓存时使用的租户标识
     * @param namespace 构建缓存所在的命名空间，留空时不查询缓存状态
     */
    public Capability available(String clusterId, String tenantId, String namespace) {
        ComponentFlagDTO ci = tektonFlag(clusterId);
        String reason = ComponentFeatureGuard.unavailableReason(ci);
        ArrayList<String> warnings = new ArrayList<String>();
        if (reason == null) {
            warnings.add(ci.warning());
            reason = workspaceUnavailableReason(clusterId, warnings);
        }
        if (reason != null) {
            return new Capability(false, reason, null);
        }
        return new Capability(true, null, cacheStatus(clusterId, tenantId, namespace),
                ComponentFeatureGuard.mergeWarnings(warnings.toArray(String[]::new)));
    }

    String tektonUnavailableReason(String clusterId) {
        // 将 Tekton 的能力状态转换为阻断原因，探测失败也会给出不可用提示。
        return ComponentFeatureGuard.unavailableReason(tektonFlag(clusterId));
    }

    private ComponentFlagDTO tektonFlag(String clusterId) {
        try {
            return componentService.flags(clusterId).get("ci");
        } catch (RuntimeException e) {
            log.warn("无法探测集群 {} 的 Tekton 状态，异常类型={}", clusterId, e.getClass().getSimpleName());
        }
        return new ComponentFlagDTO(false, "无法确认 Tekton Pipelines 状态，请重新探测", List.of());
    }

    void requireRun(String clusterId) {
        Capability result = available(clusterId);
        if (!result.available()) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                    "无法运行流水线：" + result.reason());
        }
    }

    /** 只问「能不能跑」时的形态（不回缓存状态）。 */
    public Capability available(String clusterId) {
        return available(clusterId, null, null);
    }

    private PipelineCacheStatusDTO cacheStatus(String clusterId, String tenantId, String namespace) {
        if (namespace == null || namespace.isBlank()) {
            return null;
        }
        try {
            // 两件事分开问：卷的状态在 k8s-server 里（它是卷的主人），集群前提是另一个窄投影
            return withPrerequisite(k8s.cacheStatus(clusterId, tenantId, namespace),
                    k8s.tektonScheduling(clusterId));
        } catch (Exception e) {
            log.warn("探测集群 {} 的命名空间 {} 的构建缓存失败（只影响缓存那一行），异常类型={}",
                    clusterId, namespace, e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 把「集群前提」那一段拼上。
     *
     * <p>⚠️ 前提不满足时**缓存一定用不了，哪怕那块卷好好地在那儿** —— 这种"卷没问题却用不了"的
     * 形态最容易让人以为平台坏了，所以两件事分开报（{@code exists} 照实回 true，{@code ready} 为 false）。
     */
    static PipelineCacheStatusDTO withPrerequisite(PipelineCacheStatusDTO pvc, TektonSchedulingDTO sched) {
        if (sched == null) {
            // 没探到 ≠ 探到了"没开" —— 前者是我们这边没拿到事实，别编一个值出来
            return new PipelineCacheStatusDTO(false, pvc.exists(), pvc.claimName(), pvc.capacity(),
                    "没探到集群的 Tekton 调度配置，按不支持处理（构建缓存不会启用）",
                    "Tekton coschedule = 未知", false);
        }
        boolean ok = sched.multiPvcWorkspacesAllowed();
        String value = sched.coschedule();
        String prerequisite = ok
                ? "Tekton coschedule = " + value
                : "Tekton coschedule = " + value + " —— 一个 TaskRun 挂不了两块 PVC workspace";
        if (!ok) {
            return new PipelineCacheStatusDTO(false, pvc.exists(), pvc.claimName(), pvc.capacity(),
                    "集群的 Tekton 没开 coschedule=pipelineruns，所以构建缓存启用不了"
                            + "（运行会自动退化成不共享，照样能跑）。这是集群侧配置，"
                            + "要让集群属主改 feature-flags",
                    prerequisite, false);
        }
        return new PipelineCacheStatusDTO(pvc.ready(), pvc.exists(), pvc.claimName(), pvc.capacity(),
                pvc.reason(), prerequisite, true);
    }

    /** 工作区默认使用集群默认类。旧版适配器未标注默认类时沿用动态供应能力检查。 */
    private String workspaceUnavailableReason(String clusterId, List<String> warnings) {
        try {
            List<StorageClassProvisionerDTO> classes = storageClasses.provisioners(clusterId);
            // 查询和判定共用原异常范围，任何一步失败都按工作区不可用处理。
            return storageClassIssue(classes, warnings);
        } catch (Exception e) {
            log.warn("探测集群 {} 的 StorageClass 失败，按不可用处理，异常类型={}", clusterId, e.getClass().getSimpleName());
            return "无法读取工作区 StorageClass，请重新探测";
        }
    }

    /** 新数据仅判断默认类。旧数据没有默认标记时，任一可用类即可满足工作区要求。 */
    private static String storageClassIssue(List<StorageClassProvisionerDTO> classes, List<String> warnings) {
        // 所有默认标记都缺失时才兼容旧数据。只要有显式标记，就只检查标为默认的存储类。
        boolean legacy = classes.stream().allMatch(sc -> sc.getIsDefault() == null);
        boolean available = false;
        String reason = null;
        for (StorageClassProvisionerDTO sc : classes) {
            if (!legacy && !Boolean.TRUE.equals(sc.getIsDefault())) {
                continue;
            }
            String provisioner = sc.getProvisioner();
            String issue = sc.getUnavailableReason();
            if (issue == null && (provisioner == null || provisioner.isBlank() || NO_PROVISIONER.equals(provisioner))) {
                issue = "存储类 " + sc.getName() + " 无法动态供应工作区卷（StorageClass）";
            }
            if (issue == null) {
                available = true;
                warnings.add(sc.getWarning());
            } else if (!legacy) {
                return issue;
            } else {
                reason = issue;
            }
        }
        if (available) {
            return null;
        }
        return reason != null ? reason : "创建流水线工作区需要可动态供应的默认 StorageClass";
    }

    /**
     * @param available 流水线能力是否可用
     * @param reason 不可用时**必须**给原因 —— 不然用户只看到"功能没了"
     * @param cache  构建缓存的状态；{@code null} = 没问/没探到（前端显示「—」，不当作"不可用"）
     * @param warning 能力检查警告
     */
    @Schema(description = "流水线功能可用性与构建缓存状态")
    public record Capability(
            @Schema(description = "流水线能力是否可用") boolean available,
            @Schema(description = "不可用时必须给原因") String reason,
            @Schema(description = "构建缓存的状态；null = 没问/没探到（前端显示「—」，不当作\"不可用\"）") PipelineCacheStatusDTO cache,
            @Schema(description = "能力检查警告") String warning) {
        /**
         * 创建不带降级提醒的流水线能力结果。缺少构建缓存状态不表示流水线不可用。
         *
         * @param available 流水线功能是否可用
         * @param reason 功能不可用的原因
         * @param cache 构建缓存状态，未探测或未取得结果时可为空
         */
        public Capability(boolean available, String reason, PipelineCacheStatusDTO cache) {
            this(available, reason, cache, null);
        }
    }
}
