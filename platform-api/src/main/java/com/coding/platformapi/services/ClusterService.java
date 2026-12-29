package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.CrdDTO;
import com.coding.common.models.k8s.dto.NativeAdmissionDTO;
import com.coding.common.models.k8s.dto.AdmissionWebhookDTO;
import com.coding.common.models.k8s.dto.ClusterAggregateDTO;
import com.coding.common.models.k8s.dto.ClusterEnvironment;
import com.coding.common.models.k8s.dto.ClusterOverviewDTO;
import com.coding.common.models.k8s.dto.ClusterSnapshotDTO;
import com.coding.common.models.k8s.dto.ClusterTotalDTO;
import com.coding.common.models.k8s.dto.NamespaceSnapshotDTO;
import com.coding.common.models.k8s.dto.NamespaceStatDTO;
import com.coding.common.models.k8s.dto.NamespaceStatEntry;
import com.coding.common.models.k8s.dto.NodeHealthDTO;
import com.coding.common.models.k8s.dto.NodeSummaryDTO;
import com.coding.common.utils.AESUtils;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.k8s.K8sLifecycleClient;
import com.coding.platformapi.models.ClusterCreateRequest;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.data.models.k8s.K8sCluster.Observation;
import com.coding.platformapi.models.ClusterKeyRequest;
import com.coding.platformapi.models.ClusterToggleRequest;
import com.coding.platformapi.models.ClusterUpdateRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Date;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 集群管理：kubeconfig 加密入库 + 连通性测试 + K8s 侧开通
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class ClusterService {

    private final K8sClusterMapper clusterMapper;
    private final K8sLifecycleClient adminClient;
    private final JsonMapper jsonMapper;
    private final RedisJsonCache cache;
    /** capability 列的派生判据（唯一出处，2026-10-10 从本类搬出） */
    private final ClusterCapabilityService capabilityService;
    /** ns 切片（{@code ns:<clusterId>:<namespace>}）的唯一读写入口 —— 集群这次聚合的切片经它落地，明细/合计经它读回。 */
    private final NamespaceStatService statService;
    private final TransactionTemplate tx;

    /** 集群资源聚合快照的 TTL：概览首屏 / 资源明细 / Top-N 共享同一次聚合，短缓存吸收刷新与切 tab 的连带调用。
     *  45s 同 B7 CalicoService（那里的注释也写着「同 B4」）。<b>刻意不挂手工失效点</b>：
     *  聚合内容是集群实时状态，没有"某个写路径让它在语义上过期"这一说，TTL 就是它的新鲜度上界。 */
    private static final Duration AGGREGATE_TTL = Duration.ofSeconds(45);

    /** 集群键前缀。值只放集群级事实（{@link ClusterSnapshotDTO}）；per-ns 数值在 {@code ns:} 键里。 */
    private static final String CLUSTER_KEY_PREFIX = "cluster:agg:";

    private static final TypeReference<ClusterSnapshotDTO> SNAPSHOT_TYPE = new TypeReference<>() {
    };

    @Value("${k8s.cloud.kubeconfig.aes-key:daXs1znnIStfQCVFyC8cvuS9OQZRTgeBJLLrrvu/hUM=}")
    private String AES_KEY;

    /** 新增集群。 */
    public K8sCluster create(ClusterCreateRequest req) {
        if (!StringUtils.hasText(req.getClusterName())) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "集群名称不能为空");
        }
        if (!StringUtils.hasText(req.getKubeconfig())) {
            throw new CloudPlatformException(EnumResponseType.NON_KUBE_CONFIG);
        }

        String role = normalizeRole(req.getClusterRole());
        if ("MANAGEMENT".equals(role) && clusterMapper.countByRole("MANAGEMENT") > 0) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "已经存在管理集群，全局只允许一个 MANAGEMENT");
        }

        // 连通性测试（经 k8s-server 探测，临时 client 测完即关）
        String detected = adminClient.probe(req.getKubeconfig());

        Date now = new Date(System.currentTimeMillis());
        K8sCluster cluster = new K8sCluster();
        cluster.setClusterId(ULIDGenerator.generateULID());
        cluster.setClusterName(req.getClusterName());
        cluster.setKubeconfig(AESUtils.encrypt(req.getKubeconfig(), AES_KEY));
        cluster.setDescription(req.getDescription());
        cluster.setVersion(req.getVersion());
        if (StringUtils.hasText(detected)) {
            cluster.setProbedVersionsJson(jsonMapper.writeValueAsString(
                    Map.of("version", new Observation(detected, now.getTime()))));
        }
        cluster.setIstioVersion(req.getIstioVersion());
        cluster.setCalicoVersion(req.getCalicoVersion());
        cluster.setContainerRuntime(req.getContainerRuntime());
        // ip_stack NOT NULL 且无默认值：不填则默认 IPV4，避免插入失败
        cluster.setIpStack(req.getIpStack() != null ? req.getIpStack() : K8sCluster.IPStack.IPV4);
        cluster.setPrometheusUrl(req.getPrometheusUrl());
        cluster.setGrafanaUrl(req.getGrafanaUrl());
        cluster.setObjectStorageUrl(req.getObjectStorageUrl());
        cluster.setStatus(K8sCluster.ClusterStatus.CONNECTED);
        cluster.setEnabled(1);
        cluster.setClusterRole(role);
        cluster.setCreatedAt(now);
        cluster.setUpdatedAt(now);
        try {
            // 先登记集群，管理集群的并发创建由唯一约束限制，后续开通失败仍能用该记录重试。
            clusterMapper.insert(cluster);
        } catch (DuplicateKeyException e) {
            // 生成列 management_lock 的唯一键兜住了并发创建
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "已经存在管理集群，全局只允许一个 MANAGEMENT");
        }

        try {
            // 使用已登记的集群标识执行开通，失败时将记录标记为 ERROR。
            adminClient.provisionCluster(cluster.getClusterId());
        } catch (Exception e) {
            // 开通失败：标记 ERROR，可通过 /cluster/provision 幂等重试
            K8sCluster err = new K8sCluster();
            err.setClusterId(cluster.getClusterId());
            err.setStatus(K8sCluster.ClusterStatus.ERROR);
            clusterMapper.updateByPrimaryKeySelective(err);
            if (e instanceof CloudPlatformException cpe) {
                log.error("集群 {} K8s 侧开通失败，业务码={}", cluster.getClusterId(), cpe.getCode());
                throw cpe;
            }
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "集群已登记，K8s 侧开通失败，请核对集群状态后重新开通", e);
        }
        // 开通成功后刷新 API 能力（best-effort，失败不阻塞创建）
        refreshCapabilityQuietly(cluster.getClusterId());
        // 重读开通后的集群状态，补充探测版本并在返回前移除 kubeconfig。
        return sanitize(clusterMapper.selectByPrimaryKey(cluster.getClusterId()));
    }

    /** 集群列表。 */
    public List<K8sCluster> list() {
        return clusterMapper.listAll().stream().map(this::sanitize).toList();
    }

    /**
     * 集群下拉选项（仅 id/名称/启停）：<b>轻量只读投影</b>，供「只需要一个集群选择框」的页面使用
     * （命名空间管理/编辑/概览等）。
     * <p>
     * 为什么不让它们直接调 {@link #list()}：{@code /cluster/list} 属平台管理面（含版本、描述、
     * 运行时间等集群登记信息），权限码 {@code platform:cluster:manage}；而这些页面只需要"有哪些集群"，
     * 权限码是 {@code platform:allocation:list}。让它们调 {@code /cluster/list} 会逼着把平台管理面
     * 下放给只做命名空间运维的角色 —— 那是「前端主动越权」的根因之一，加权限位门控只是掩盖它。
     * 正确做法是暴露一个与需求同粒度的窄端点。
     */
    public List<ClusterOption> options() {
        return clusterMapper.listAll().stream()
                .map(c -> new ClusterOption(c.getClusterId(), c.getClusterName(), c.getEnabled(), c.getIpStack()))
                .toList();
    }

    /**
     * 集群下拉选项（窄投影）：定位与渲染所必需的最小字段集 ——
     * id/名称/启停（选择框）+ ipStack（命名空间编辑器的 IP 池候选门禁要用）。
     * 刻意<b>不含</b> version/描述/prometheusUrl/grafanaUrl 等集群登记信息与内网拓扑。
     *
     * @param clusterId 集群标识
     * @param clusterName 集群名称
     * @param enabled 是否启用
     * @param ipStack 集群 IP 协议栈
     */
    @Schema(description = "集群选择项的基本信息与 IP 协议栈")
    public record ClusterOption(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "集群名称") String clusterName,
            @Schema(description = "是否启用") Integer enabled,
            @Schema(description = "集群 IP 协议栈") K8sCluster.IPStack ipStack) {
    }

    /** 集群详情。 */
    public K8sCluster get(ClusterKeyRequest req) {
        // 检查集群存在且未删除，再从返回记录中移除连接配置。
        return sanitize(require(req.getClusterId()));
    }

    /** 更新集群。 */
    public K8sCluster update(ClusterUpdateRequest req) {
        K8sCluster old = require(req.getClusterId());
        K8sCluster upd = new K8sCluster();
        upd.setClusterId(req.getClusterId());

        if (StringUtils.hasText(req.getClusterRole())) {
            upd.setClusterRole(normalizeRole(req.getClusterRole()));
        }

        // kubeconfig：留空 = 保留原值；填写 = 重新探测 + 重新加密
        boolean kubeconfigChanged = false;
        if (StringUtils.hasText(req.getKubeconfig())) {
            adminClient.probe(req.getKubeconfig());
            // AES 每次随机 salt/IV，密文不可直接比对；解密旧值与新明文比对判定是否变化
            String oldPlain = old.getKubeconfig() != null ? AESUtils.decrypt(old.getKubeconfig(), AES_KEY) : null;
            kubeconfigChanged = !req.getKubeconfig().equals(oldPlain);
            if (kubeconfigChanged) {
                upd.setKubeconfig(AESUtils.encrypt(req.getKubeconfig(), AES_KEY));
            }
        }

        upd.setClusterName(req.getClusterName());
        upd.setDescription(req.getDescription());
        upd.setVersion(req.getVersion());
        upd.setIstioVersion(req.getIstioVersion());
        upd.setCalicoVersion(req.getCalicoVersion());
        upd.setContainerRuntime(req.getContainerRuntime());
        upd.setIpStack(req.getIpStack());
        upd.setPrometheusUrl(req.getPrometheusUrl());
        upd.setGrafanaUrl(req.getGrafanaUrl());
        // 空串 = 显式清空（回到「按组件安装位置推导」），null = 该字段没传、保持原值
        upd.setObjectStorageUrl(req.getObjectStorageUrl() == null ? null : req.getObjectStorageUrl().trim());
        // 镜像仓库：空串 = 清空（回退到 Harbor 安装记录/平台默认），null = 保持原值
        upd.setImageRegistryHost(req.getImageRegistryHost() == null
                ? null : req.getImageRegistryHost().trim());
        upd.setImageRegistryProject(req.getImageRegistryProject() == null
                ? null : req.getImageRegistryProject().trim());
        upd.setUpdatedAt(new Date(System.currentTimeMillis()));
        // 集群角色和配置在生命周期锁内更新，后续连接处理不占用写事务。
        saveLifecycleChange(upd);
        // kubeconfig 变化 → 旧连接作废，显式失效缓存（不依赖下面的能力探测是否成功）；能力可能变则附带重探
        if (kubeconfigChanged) {
            // 先让旧客户端失效，避免能力探测失败后仍复用旧凭据。
            evictClientQuietly(req.getClusterId());
            // 重新读取 API 能力，失败不回滚已保存的连接配置。
            refreshCapabilityQuietly(req.getClusterId());
        }
        // 返回数据库中的最新配置及探测结果，清除 kubeconfig 后才交给调用方。
        return sanitize(clusterMapper.selectByPrimaryKey(req.getClusterId()));
    }

    /** 启用/禁用集群。 */
    public K8sCluster toggleEnabled(ClusterToggleRequest req) {
        if (req.getEnabled() == null || (req.getEnabled() != 0 && req.getEnabled() != 1)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "enabled 只能为 0 或 1");
        }
        K8sCluster upd = new K8sCluster();
        upd.setClusterId(req.getClusterId());
        upd.setEnabled(req.getEnabled());
        upd.setUpdatedAt(new Date(System.currentTimeMillis()));
        // 通过生命周期锁核验当前集群角色，避免并发停用管理集群。
        saveLifecycleChange(upd);
        log.info("集群 {} 启用状态变更为 {}", req.getClusterId(), req.getEnabled());
        if (req.getEnabled() == 1) {
            // 重新启用 → API 能力可能变，重新探测（best-effort；内部会 evict+重建 admin client）
            refreshCapabilityQuietly(req.getClusterId());
        } else {
            // 立即回收接收请求的执行面连接；其余副本按库中配置版本与启停状态自行失效。
            evictClientQuietly(req.getClusterId());
        }
        // 重新读取最终启用状态，返回时仍移除集群连接凭据。
        return sanitize(clusterMapper.selectByPrimaryKey(req.getClusterId()));
    }

    /**
     * 软删除（K8s 侧对象保留，如需彻底清理后续由运维处理）
     */
    public void delete(ClusterKeyRequest req) {
        K8sCluster upd = new K8sCluster();
        upd.setClusterId(req.getClusterId());
        upd.setDeletedAt(new Date(System.currentTimeMillis()));
        upd.setUpdatedAt(new Date(System.currentTimeMillis()));
        saveLifecycleChange(upd);
        // 提前释放连接；新请求的版本查询会过滤软删记录。
        evictClientQuietly(req.getClusterId());
    }

    /**
     * 重新执行 K8s 侧开通（幂等）：创建失败重试 / 集群数据面重建后恢复
     */
    public K8sCluster provision(ClusterKeyRequest req) {
        // 重新开通前拒绝已删除或已停用的集群。
        requireEnabled(req.getClusterId());
        // 对原集群标识重试执行面开通，复用已登记的连接配置。
        adminClient.provisionCluster(req.getClusterId());
        // 重读开通结果并移除 kubeconfig，响应不携带连接密文。
        return sanitize(clusterMapper.selectByPrimaryKey(req.getClusterId()));
    }

    /**
     * 刷新集群 API 能力：k8s-server 探测（getApiGroups）→ 序列化 JSON → 写 k8s_cluster.capability。
     */
    private void doRefresh(String clusterId) {
        Map<String, List<String>> capability = adminClient.refreshCapability(clusterId);
        K8sCluster upd = new K8sCluster();
        upd.setClusterId(clusterId);
        upd.setCapability(jsonMapper.writeValueAsString(capability));
        upd.setUpdatedAt(new Date(System.currentTimeMillis()));
        clusterMapper.updateByPrimaryKeySelective(upd);
        log.info("集群 {} API 能力已刷新（{} 个 group）", clusterId, capability.size());
    }

    /**best-effort：失败仅告警、不阻塞主流程，能力保持旧值（create / update-kubeconfig 变化 / enable 自动触发用） */
    public void refreshCapabilityQuietly(String clusterId) {
        try {
            doRefresh(clusterId);
        } catch (Exception e) {
            log.warn("集群 {} API 能力刷新失败（保持旧值）", clusterId, FailureDiagnostics.diagnostic(e));
        }
    }

    /**严格：异常透出给调用方（手动「刷新集群能力」按钮用） */
    public void refreshCapabilityStrict(String clusterId) {
        doRefresh(clusterId);
    }

    /**
     * 读集群 API 能力（k8s_cluster.capability 列，JSON：group→versions[]）。
     * <p>判据（含「空列 = 未探测」的口径）在 {@link ClusterCapabilityService}，本方法只是本服务对外的转发口。
     */
    public Map<String, List<String>> getCapability(String clusterId) {
        return capabilityService.groups(clusterId);
    }

    // ==================== 集群概览（B4） ====================

    /**
     * 集群快照（{@code cluster:agg:<id>} 的值）：<b>只放集群级事实</b>（节点健康/容量、存储、命名空间名索引、
     * {@code sampledAt}）。缓存优先；未命中 → 调一次聚合 → 写集群键 + 把这批切片写 N 个 ns 键
     * （同一 {@code sampledAt}，一次采样）。聚合不可用 → null（降级，不抛）。
     * <p>对外的只读复用口：租户概览借它拿到"集群是否可用 + 要不要读哪些 ns 键"，语义同
     * {@code WorkloadService} 借 {@code GatewayService} 的先例（只读、不改状态）。
     */
    public ClusterSnapshotDTO snapshot(String clusterId) {
        try {
            return cache.get(CLUSTER_KEY_PREFIX + clusterId, AGGREGATE_TTL, SNAPSHOT_TYPE,
                    () -> loadSnapshot(clusterId));
        } catch (Exception e) {
            log.warn("集群 {} 资源快照不可用，概览聚合数据暂不可用", clusterId, FailureDiagnostics.diagnostic(e));
            return null;
        }
    }

    /**
     * 未命中时的装配：一次聚合 → 集群键 + 切片写 ns 键（同一 sampledAt）。
     * <p>切片来源是聚合响应里携带的 {@code namespaceSnapshots}（k8s-core 按 ns 切片、**每 ns 计数全量、
     * 名单各自封顶**）—— <b>不是</b>把全局封顶的那两个名单分桶（那样会把大 ns 的计数挤掉）。
     */
    private ClusterSnapshotDTO loadSnapshot(String clusterId) {
        ClusterAggregateDTO agg = adminClient.resourceAggregate(clusterId);
        if (agg == null) {
            return null;   // 失败/降级不缓存（RedisJsonCache 既有语义），下次重试
        }
        // 写入缓存前交叉核对总数、命名空间名单和切片。仅凭切片重建名单会把漏行掩盖为正常结果。
        if (agg.getTotal() == null || agg.getNamespaces() == null
                || agg.getNamespaces().size() != agg.getTotal().getNamespaceCount()) {
            throw new IllegalStateException("集群聚合的命名空间数量不一致");
        }
        List<String> names = agg.getNamespaces().stream().map(NamespaceStatDTO::getNamespace).sorted().toList();
        List<NamespaceSnapshotDTO> slices = agg.getNamespaceSnapshots();
        NamespaceStatMerge.requireComplete(names, slices);
        long sampledAt = System.currentTimeMillis();
        // 集群键与这次写入的 N 个 ns 键共享同一采样时刻（一次采样）
        slices.forEach(s -> s.setSampledAt(sampledAt));
        statService.putClusterSlices(clusterId, slices);

        ClusterSnapshotDTO snap = new ClusterSnapshotDTO();
        snap.setServerVersion(agg.getServerVersion());
        snap.setContainerRuntime(agg.getContainerRuntime());
        snap.setNodeHealth(agg.getNodeHealth());
        snap.setNodeCapacity(agg.getNodeCapacity());
        snap.setStorage(agg.getStorage());
        snap.setNamespaceNames(names);
        snap.setSampledAt(sampledAt);
        return snap;
    }

    /**
     * 概览首屏：一次返回「总量 + 健康/异常 + 存储 + 能力」，<b>不灌 per-ns 全量</b>
     * （那是 {@link #resourceBreakdown} 懒加载的事）。
     *
     * <p><b>口径</b>：per-ns 与合计（总量行、异常/不健康名单与计数、reason 分组）都由本次拿到的
     * <b>ns 切片现算</b>（{@link NamespaceStatMerge}）—— 同一屏上「合计 = Σ明细」恒成立；只有节点/存储/能力
     * 这些集群级事实取自集群键。
     *
     * <p><b>降级</b>：聚合来源（k8s-server → admin client → 集群）不可用时，聚合派生段整体为 null
     * （{@link ClusterOverviewDTO} 的字段语义），前端显示「—」；<b>基本信息不受影响</b> ——
     * 它读 DB（{@code /cluster/get}），与集群当前是否连得上无关。
     * 这也是 spec §7「集群断开时基本信息可见」的落点。
     * <p>能力/组件状态不在本响应里：组件清单走 {@code /cluster/components}（S1.2 起是唯一出处）。
     */
    public ClusterOverviewDTO overview(String clusterId) {
        // 先确认集群记录有效，再尝试获取可能暂不可用的运行快照。
        K8sCluster cluster = require(clusterId);
        ClusterSnapshotDTO snap = snapshot(clusterId);

        ClusterOverviewDTO out = new ClusterOverviewDTO();
        if (snap != null) {
            out.setServerVersion(snap.getServerVersion());
            out.setContainerRuntime(snap.getContainerRuntime());
            out.setSampledAt(snap.getSampledAt());
            try {
                // 与资源明细共用完整性校验。空空间应有零值行，缺数时整段降级。
                List<NamespaceSnapshotDTO> slices = clusterRows(clusterId, snap);
                // 只用已通过完整性检查的命名空间切片计算集群资源总量。
                ClusterTotalDTO total = NamespaceStatMerge.total(slices);
                // PV 是 cluster-scoped：任何单个 ns 切片里都没有它，从集群键的 storage 补
                total.setPvCount(snap.getStorage() == null ? 0 : snap.getStorage().getPvCount());
                out.setResourceTotal(total);
                out.setResourceCapacity(snap.getNodeCapacity());
                out.setStorage(snap.getStorage());
                // 合并各空间的异常 Pod 明细，按概览展示上限截取。
                out.setAbnormalPods(NamespaceStatMerge.abnormalPods(slices, NamespaceStatMerge.ABNORMAL_POD_CAP));
                // 异常总数独立汇总，避免用截断后的明细条数替代。
                out.setAbnormalPodTotal(NamespaceStatMerge.abnormalTotal(slices));
                // 按原因合并各命名空间的异常计数，供概览展示分类分布。
                out.setAbnormalPodReasonCounts(NamespaceStatMerge.abnormalReasonCounts(slices));
                // 不健康工作负载使用独立的展示上限，与异常 Pod 列表分开。
                out.setUnhealthyWorkloads(NamespaceStatMerge.unhealthyWorkloads(slices, NamespaceStatMerge.UNHEALTHY_WORKLOAD_CAP));
                // 从原始切片汇总不健康工作负载总数，保留超出列表上限的部分。
                out.setUnhealthyWorkloadTotal(NamespaceStatMerge.unhealthyTotal(slices));
                // 按节点 Ready 状态汇总数量，资源压力不会单独改变 Ready 计数。
                out.setNodeSummary(nodeSummary(snap.getNodeHealth()));
                // 关注列表还包含有资源压力的 Ready 节点，范围比未就绪节点更广。
                out.setUnhealthyNodes(unhealthyNodes(snap.getNodeHealth()));
            } catch (Exception e) {
                // 切片不完整时停止聚合，保留已经取得的集群版本、运行时和采样时间等信息。
            log.warn("集群 {} 的命名空间统计不完整，概览聚合数据暂不可用", clusterId, FailureDiagnostics.diagnostic(e));
            }
        }
        return out;
    }

    /** 列出集群 CRD 和转换 Webhook 状态。 */
    public List<CrdDTO> crds(CrdDTO.Query query) {
        require(query.clusterId());
        return adminClient.crds(query);
    }

    /** 分页查看自定义资源实例。 */
    public CrdDTO.Page crdInstances(CrdDTO.Query query) {
        require(query.clusterId());
        return adminClient.crdInstances(query);
    }

    /** 查看 CRD 或实例的脱敏 YAML。 */
    public String crdYaml(CrdDTO.Query query) {
        require(query.clusterId());
        return adminClient.crdYaml(query);
    }

    /**
     * 查询原生准入策略和绑定。
     *
     * @param clusterId 目标集群标识
     */
    public NativeAdmissionDTO nativeAdmission(String clusterId) {
        require(clusterId);
        return adminClient.nativeAdmission(clusterId);
    }

    /** 预检原生准入策略或绑定。 */
    public NativeAdmissionDTO.Preview previewPolicy(NativeAdmissionDTO.Request request) {
        require(request.clusterId());
        return adminClient.previewPolicy(request);
    }

    /** 提交原生准入策略或绑定变更。 */
    public void changePolicy(NativeAdmissionDTO.Request request) {
        require(request.clusterId());
        adminClient.changePolicy(request);
    }

    /** 查看脱敏 Webhook 配置与可能匹配的命名空间。 */
    public AdmissionWebhookDTO.Preview webhookPreview(AdmissionWebhookDTO.Request request) {
        require(request.clusterId());
        return adminClient.webhookPreview(request);
    }

    /** 确认目标集群后提交准入 Webhook 变更。 */
    public String changeWebhook(AdmissionWebhookDTO.Request request) {
        require(request.clusterId());
        return adminClient.changeWebhook(request);
    }

    /**
     * 集群准入 Webhook 及后端诊断（只读）。
     *
     * @param clusterId 目标集群标识
     */
    public List<AdmissionWebhookDTO> admissionWebhooks(String clusterId) {
        require(clusterId);
        return adminClient.admissionWebhooks(clusterId);
    }

    /**
     * 资源明细：per-namespace 行（「资源明细」tab 打开时才拉，懒加载），每行回带 {@code quotaState}。
     * <p>与 overview 同源（同一份被缓存的集群键 + 同一批 ns 切片），所以两个 tab 的数字天然一致，
     * 也不会因为两次查询之间的集群变化而互相矛盾。集群快照不可用 → null（前端「—」）。
     * <p>{@code quotaState} 的判定只在 {@link QuotaClassifier} 一处，前端不再自己按前缀判。
     */
    public List<NamespaceStatEntry> resourceBreakdown(String clusterId) {
        require(clusterId);
        ClusterSnapshotDTO snap = snapshot(clusterId);
        if (snap == null) {
            return null;
        }
        try {
            // 完整名单校验通过后，再按各空间自身的配额信息生成明细。
            return clusterRows(clusterId, snap).stream()
                    .map(s -> new NamespaceStatEntry(clusterId, s, QuotaClassifier.state(s.getStat())))
                    .toList();
        } catch (Exception e) {
            //ns 切片不可用 → 明细整体降级为 null（前端「—」），绝不让 /cluster/resource-breakdown 500。
            log.warn("集群 {} 的命名空间统计不完整，资源明细暂不可用", clusterId, FailureDiagnostics.diagnostic(e));
            return null;
        }
    }

    /** 保留对额外空占位的兼容。过滤后必须仍能为每个空间提供唯一对应的统计行。 */
    private List<NamespaceSnapshotDTO> clusterRows(String clusterId, ClusterSnapshotDTO snapshot) {
        List<String> names = snapshot.getNamespaceNames();
        List<NamespaceSnapshotDTO> rows = statService.rows(null, clusterId, names);
        List<NamespaceSnapshotDTO> present = rows == null ? null : rows.stream().filter(Objects::nonNull).toList();
        NamespaceStatMerge.requireComplete(names, present);
        return present;
    }

    private static NodeSummaryDTO nodeSummary(List<NodeHealthDTO> nodes) {
        List<NodeHealthDTO> list = orEmpty(nodes);
        int ready = (int) list.stream().filter(NodeHealthDTO::isReady).count();
        NodeSummaryDTO s = new NodeSummaryDTO();
        s.setTotal(list.size());
        s.setReady(ready);
        s.setNotReady(list.size() - ready);
        return s;
    }

    private static <T> List<T> orEmpty(List<T> list) {
        return list == null ? List.of() : list;
    }

    /** 首屏「该看哪里」：未 Ready <b>或</b> 有 pressure 的节点（Ready 但有 DiskPressure 同样在丢调度）。 */
    private static List<NodeHealthDTO> unhealthyNodes(List<NodeHealthDTO> nodes) {
        if (nodes == null) {
            return null;
        }
        return nodes.stream()
                .filter(n -> !n.isReady() || (n.getPressures() != null && !n.getPressures().isEmpty()))
                .toList();
    }

    /**best-effort 失效 k8s-server 侧 client 缓存：失败仅告警、不阻塞主流程（缓存惰性，下次访问/重启后自愈） */
    private void evictClientQuietly(String clusterId) {
        try {
            adminClient.evictClusterClient(clusterId);
        } catch (Exception e) {
            log.warn("集群 {} client 缓存失效失败（下次访问或重启后自愈）", clusterId, FailureDiagnostics.diagnostic(e));
        }
    }

    /**
     * 平台访问该集群对象存储（S3）的地址；**空 = 没配**，调用方按组件安装位置推导。
     *
     * <p>为什么是每集群一条而不是全局配置/安装表单：地址取决于「哪个集群 + 平台从哪一侧访问」，
     * 平台在集群内用 ClusterIP、在集群外用节点暴露地址。与 {@code prometheus_url} 同形。
     */
    public String objectStorageUrl(String clusterId) {
        return require(clusterId).getObjectStorageUrl();
    }

    /** 该集群的镜像仓库地址（host[:端口]，不带 scheme）；空 = 交给上层回退到 Harbor 安装记录/平台默认 */
    public String imageRegistryHost(String clusterId) {
        return require(clusterId).getImageRegistryHost();
    }

    /** 该集群的镜像仓库项目；空 = 平台默认 */
    public String imageRegistryProject(String clusterId) {
        return require(clusterId).getImageRegistryProject();
    }

    /**
     * 平台自身所在集群（画像 {@code MANAGEMENT}，全局唯一）；没有则 null。
     *
     * <p>业务集群**装不了 Harbor**，所以「镜像从哪来」这件事要回退到这台集群上装的那一个。
     */
    public String managementClusterId() {
        return clusterMapper.listAll().stream()
                .filter(c -> c.getDeletedAt() == null)
                .filter(c -> "MANAGEMENT".equalsIgnoreCase(c.getClusterRole()))
                .map(K8sCluster::getClusterId)
                .findFirst()
                .orElse(null);
    }

    /** 在同一事务内锁定集群生命周期记录、核验当前角色及启用状态并写入变更。 */
    private void saveLifecycleChange(K8sCluster patch) {
        tx.executeWithoutResult(status -> {
            String id = patch.getClusterId();
            // 先加锁再读取当前角色和启用状态，后续校验与更新在同一事务中完成。
            clusterMapper.lockLifecycle(id);
            // 读取加锁后的有效记录，避免用锁外旧状态决定能否变更角色或停用。
            K8sCluster current = require(id);
            // 历史记录未填角色时按业务集群判断，再检查管理集群的唯一性和启停限制。
            String role = normalizeRole(current.getClusterRole());
            boolean disable = Integer.valueOf(0).equals(patch.getEnabled());
            boolean changeRole = patch.getClusterRole() != null && !role.equals(patch.getClusterRole());
            if (disable && "MANAGEMENT".equals(role)) {
                throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,"管理集群不可停用");
            }
            if (changeRole && "MANAGEMENT".equals(patch.getClusterRole())) {
                if (!Integer.valueOf(1).equals(current.getEnabled())) {
                    throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,"请先启用业务集群，再设为管理集群");
                }
                if (clusterMapper.countByRole("MANAGEMENT") > 0) {
                    throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,"已经存在管理集群，全局只允许一个 MANAGEMENT");
                }
            }
            // 在生命周期锁所在事务中写入已通过校验的变更字段。
            clusterMapper.updateByPrimaryKeySelective(patch);
        });
    }

    private K8sCluster require(String clusterId) {
        K8sCluster cluster = clusterMapper.selectByPrimaryKey(clusterId);
        if (cluster == null || cluster.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_NOT_EXIST);
        }
        return cluster;
    }

    private K8sCluster requireEnabled(String clusterId) {
        K8sCluster cluster = require(clusterId);
        if (cluster.getEnabled() != 1) {
            throw new CloudPlatformException(EnumResponseType.CLUSTER_DISABLED);
        }
        return cluster;
    }

    /** 空角色按业务集群处理，显式值只接受 BUSINESS 或 MANAGEMENT。 */
    static String normalizeRole(String raw) {
        if (!StringUtils.hasText(raw)) {
            return "BUSINESS";
        }
        String role = raw.trim().toUpperCase();
        if (!"MANAGEMENT".equals(role) && !"BUSINESS".equals(role)) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                    "clusterRole 只能是 MANAGEMENT 或 BUSINESS");
        }
        return role;
    }

    /** 组件安装用：取该集群的画像，缺省 BUSINESS */
    public String requireProfile(String clusterId) {
        K8sCluster cluster = require(clusterId);
        return normalizeRole(cluster.getClusterRole());
    }

    /**
     * 集群名 —— recipe values 的 {@code ${cluster.name}} 用它（Thanos 的 externalLabels 按它过滤）。
     * 与 {@link #requireProfile} 一样，集群不存在时抛错。
     */
    public String requireName(String clusterId) {
        return require(clusterId).getClusterName();
    }

    private Map<String, Observation> observations(K8sCluster cluster) {
        if (StringUtils.hasText(cluster.getProbedVersionsJson())) {
            try {
                Map<String, Observation> values = jsonMapper.readValue(cluster.getProbedVersionsJson(),
                        new TypeReference<Map<String, Observation>>() {});
                return values == null ? Map.of() : values;
            } catch (RuntimeException invalid) {
                log.warn("集群 {} 的版本快照无法解析，回退到登记值", cluster.getClusterId());
            }
        }
        return Map.of();
    }

    /**
     * 跨实例读取组件状态时所需的集群快照。
     *
     * @param revision 当前连接版本，重新配置连接后旧缓存不可复用
     * @param latestSample 已保存各字段中最新的采样时间，尚无结果时为零
     */
    record ProbeState(long revision, long latestSample) {}

    /** 不持有行锁发起远端请求。集群已禁用或删除时，不再读取或发布共享缓存。 */
    ProbeState probeState(String clusterId) {
        K8sCluster state = clusterMapper.selectProbedVersions(clusterId);
        if (state == null) {
            return null;
        }
        long latest = observations(state).values().stream().filter(Objects::nonNull)
                .mapToLong(Observation::sampledAt).max().orElse(0);
        return new ProbeState(state.getConnectionRevision(), latest);
    }

    /** 保存本次集群探测得到的版本信息。 */
    List<String> saveProbedVersions(String id, long revision, long sampledAt, List<ComponentStatusDTO> components) {
        if (revision < 0) {
            return List.of();
        }
        Map<String, Observation> patch = new LinkedHashMap<>();
        try {
            ClusterEnvironment env = adminClient.environment(id);
            if (env != null) {
                if (StringUtils.hasText(env.serverVersion())) {
                    patch.put("version", new Observation(env.serverVersion(), sampledAt));
                }
                if (StringUtils.hasText(env.containerRuntime())) {
                    patch.put("containerRuntime", new Observation(env.containerRuntime(), sampledAt));
                }
            }
        } catch (RuntimeException unavailable) {
            log.warn("集群 {} 无法探测版本和运行时，保留上次结果", id, FailureDiagnostics.diagnostic(unavailable));
        }
        for (ComponentStatusDTO row : components) {
            if (!"istio".equals(row.getCode()) && !"calico".equals(row.getCode())) {
                continue;
            }
            String key = row.getCode() + "Version";
            // 明确未安装时写入空版本。健康或不健康状态下有版本号才更新，其他状态保留旧值。
            if (ClusterComponentService.NOT_INSTALLED.equals(row.getState())) {
                patch.put(key, new Observation(null, sampledAt));
            }
            else if ((ClusterComponentService.HEALTHY.equals(row.getState()) || ClusterComponentService.UNHEALTHY.equals(row.getState()))
                    && StringUtils.hasText(row.getVersion())) {
                patch.put(key, new Observation(row.getVersion(), sampledAt));
            }
        }
        if (patch.isEmpty()) {
            return List.of();
        }
        // 所有网络请求结束后再锁行。并发重探时逐项保留较新的结果。
        return tx.execute(ignored -> {
            K8sCluster current = clusterMapper.lockProbedVersions(id);
            // 探测期间连接配置的版本号若已变化，整批结果都不写回。
            if (current == null || current.getConnectionRevision() != revision) {
                return List.of();
            }
            HashMap<String, Observation> merged = new HashMap<>(observations(current));
            patch.keySet().removeIf(key -> merged.get(key) != null && merged.get(key).sampledAt() > sampledAt);
            if (patch.isEmpty()) {
                return List.of();
            }
            merged.putAll(patch);
            return clusterMapper.saveProbedVersions(id, revision, jsonMapper.writeValueAsString(merged)) == 1
                    ? List.copyOf(patch.keySet()) : List.of();
        });
    }

    private K8sCluster sanitize(K8sCluster cluster) {
        // 先还原可展示的探测版本，返回前清除 kubeconfig，即使是密文也不下发。
        cluster.setProbedVersions(observations(cluster));
        cluster.setKubeconfig(null);
        return cluster;
    }

}
