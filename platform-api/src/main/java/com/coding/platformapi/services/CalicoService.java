package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.BgpConfigurationDTO;
import com.coding.common.models.k8s.dto.BgpFilterDTO;
import com.coding.common.models.k8s.dto.BgpPeerDTO;
import com.coding.common.models.k8s.CalicoPolicyKind;
import com.coding.common.models.k8s.dto.CalicoPolicyResourceDTO;
import com.coding.common.models.k8s.dto.CalicoFormOptionDTO;
import com.coding.common.models.k8s.dto.IpamBlockStatDTO;
import com.coding.common.models.k8s.dto.IpamIpDetailDTO;
import com.coding.common.models.k8s.dto.IpoolDTO;
import com.coding.common.models.k8s.dto.IpReservationDTO;
import com.coding.common.models.k8s.dto.PoolIpamSummaryDTO;
import com.coding.common.models.k8s.dto.SecretRefOptionDTO;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.k8s.K8sCalicoClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.List;
import java.util.function.Supplier;
import tools.jackson.core.type.TypeReference;

/**
 * Calico 业务层：IPPool 读写 + IPAM 派生查询编排（降级 + TTL 缓存）+ IPPool 删除守卫。
 * <p>降级原则（spec §9）：某源不可用（集群断开 / capability 缺失 / admin RBAC 未覆盖 crd.projectcalico.org）
 * → 该段返回 null/空，前端显示「—」，不整页崩。IPAM 派生结果加短 TTL 缓存（45s），避免反复全量扫 claimed 集 M。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class CalicoService {

    private final K8sCalicoClient k8s;
    private final RedisJsonCache cache;
    private final ComponentFeatureGuard featureGuard;
    private final ClusterCapabilityService capabilities;

    private void requireApi(String clusterId, CalicoApi api, String action) {
        featureGuard.require(clusterId, api.feature, action);
        // 组件旗标有短期缓存。实际调用前仍要校验最新的 API 能力快照。
        String reason = api.unavailableReason(capabilities.groups(clusterId));
        if (reason != null) {
            throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED, "无法" + action + "：" + reason);
        }
    }

    /** 新增绑定或固定地址才需要门禁，允许保留、删减和清空。 */
    static boolean addsValues(List<String> next, List<String> current) {
        return next != null && !next.isEmpty() && (current == null || !current.containsAll(next));
    }

    /** IPAM 派生结果 TTL：同 B4，短缓存吸收高频刷新，过期重算。 */
    private static final Duration CACHE_TTL = Duration.ofSeconds(45);

    /** 各查询的反序列化类型（Redis 里存 JSON） */
    private static final TypeReference<PoolIpamSummaryDTO> SUMMARY_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<IpamBlockStatDTO>> BLOCKS_TYPE = new TypeReference<>() {};
    private static final TypeReference<Boolean> BOOL_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<String>> STRING_LIST_TYPE = new TypeReference<>() {};
    private static final TypeReference<List<IpamIpDetailDTO>> IP_DETAIL_TYPE = new TypeReference<>() {};

    // ==================== IPPool CRUD（delete 带守卫） ====================

    /** 列出 IPPool（body 传 clusterId/labelSelector）。 */
    public List<IpoolDTO> listIppools(IpoolDTO query) {
        return k8s.listIppools(query);
    }

    /**
     * 查询 IPPool。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public IpoolDTO getIppool(String clusterId, String name) {
        return k8s.getIppool(clusterId, name);
    }

    /**
     * 查询 IPPool YAML（只读）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public String ippoolYaml(String clusterId, String name) {
        return k8s.ippoolYaml(clusterId, name);
    }

    /** 创建 IPPool。 */
    public IpoolDTO createIppool(IpoolDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "创建地址池");
        return k8s.createIppool(dto);
    }

    /** 更新 IPPool。 */
    public IpoolDTO updateIppool(IpoolDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "更新地址池");
        return k8s.updateIppool(dto);
    }

    /**
     * 删除守卫（spec §5.3）：先取池 allocated——>0 拒绝（「仍有 N 个已分配 IP」）；=0 放行。
     * 汇总不可用（crd 缺失 / 集群断开）→ 无法确认占用，保守拒绝，避免误删在用池。默认池因恒有占用被天然保护。
     */
    public void deleteIppool(String clusterId, String name) {
        PoolIpamSummaryDTO s = freshSummary(clusterId, name);
        if (s == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "无法确认池「" + name + "」内是否有已分配 IP，请手动确认后再删除");
        }
        if (s.getAllocated() > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "该池仍有 " + s.getAllocated() + " 个已分配 IP，无法删除；请先释放/迁移");
        }
        k8s.deleteIppool(clusterId, name);
    }

    // ==================== IPReservation CRUD（删除=释放保留段，无守卫）★保留 IP ====================

    /** 列出 IPReservation（body 传 clusterId/labelSelector）。 */
    public List<IpReservationDTO> listIpreervations(IpReservationDTO query) {
        return k8s.listIpreervations(query);
    }

    /**
     * 查询 IPReservation。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public IpReservationDTO getIpreervation(String clusterId, String name) {
        return k8s.getIpreervation(clusterId, name);
    }

    /**
     * 查询 IPReservation YAML（只读）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public String ipreservationYaml(String clusterId, String name) {
        return k8s.ipreservationYaml(clusterId, name);
    }

    /** 创建 IPReservation（保留段）。 */
    public IpReservationDTO createIpreervation(IpReservationDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "创建保留 IP");
        return k8s.createIpreervation(dto);
    }

    /** 更新 IPReservation（改保留段）。 */
    public IpReservationDTO updateIpreervation(IpReservationDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "更新保留 IP");
        return k8s.updateIpreervation(dto);
    }

    /** 删除=释放保留段：IP 回到自动分配池，无占用风险，直接透传。 */
    public void deleteIpreervation(String clusterId, String name) {
        k8s.deleteIpreervation(clusterId, name);
    }

    // ==================== BGP*（Configuration 写仅平台管理员——权限在端点层 code 收敛） ====================

    /** 列出 BGPConfiguration（body 传 clusterId/labelSelector）。 */
    public List<BgpConfigurationDTO> listBgpConfigurations(BgpConfigurationDTO query) {
        return k8s.listBgpConfigurations(query);
    }

    /**
     * 查询 BGPConfiguration。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public BgpConfigurationDTO getBgpConfiguration(String clusterId, String name) {
        return k8s.getBgpConfiguration(clusterId, name);
    }

    /**
     * 查询 BGPConfiguration YAML（只读）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public String bgpConfigurationYaml(String clusterId, String name) {
        return k8s.bgpConfigurationYaml(clusterId, name);
    }

    /** BGPConfiguration 是集群全局 BGP 默认配置，误改可能中断节点间/对外 BGP——仅平台管理员可达（端点层鉴权）。 */
    public BgpConfigurationDTO createBgpConfiguration(BgpConfigurationDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "创建 BGP 配置");
        return k8s.createBgpConfiguration(dto);
    }

    /** 更新 BGPConfiguration（仅平台管理员）。 */
    public BgpConfigurationDTO updateBgpConfiguration(BgpConfigurationDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "更新 BGP 配置");
        return k8s.updateBgpConfiguration(dto);
    }

    /**
     * 删除 BGPConfiguration（仅平台管理员）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public void deleteBgpConfiguration(String clusterId, String name) {
        k8s.deleteBgpConfiguration(clusterId, name);
    }

    /** 列出 BGPPeer（body 传 clusterId/labelSelector）。 */
    public List<BgpPeerDTO> listBgpPeers(BgpPeerDTO query) {
        return k8s.listBgpPeers(query);
    }

    /**
     * 查询 BGPPeer。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public BgpPeerDTO getBgpPeer(String clusterId, String name) {
        return k8s.getBgpPeer(clusterId, name);
    }

    /**
     * 查询 BGPPeer YAML（只读）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public String bgpPeerYaml(String clusterId, String name) {
        return k8s.bgpPeerYaml(clusterId, name);
    }

    /** 创建 BGPPeer。 */
    public BgpPeerDTO createBgpPeer(BgpPeerDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "创建 BGP 对等体");
        return k8s.createBgpPeer(dto);
    }

    /** 更新 BGPPeer。 */
    public BgpPeerDTO updateBgpPeer(BgpPeerDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "更新 BGP 对等体");
        return k8s.updateBgpPeer(dto);
    }

    /**
     * 删除 BGPPeer。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public void deleteBgpPeer(String clusterId, String name) {
        k8s.deleteBgpPeer(clusterId, name);
    }

    /** 列出 BGPFilter（body 传 clusterId/labelSelector）。 */
    public List<BgpFilterDTO> listBgpFilters(BgpFilterDTO query) {
        return k8s.listBgpFilters(query);
    }

    /**
     * 查询 BGPFilter。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public BgpFilterDTO getBgpFilter(String clusterId, String name) {
        return k8s.getBgpFilter(clusterId, name);
    }

    /**
     * 查询 BGPFilter YAML（只读）。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public String bgpFilterYaml(String clusterId, String name) {
        return k8s.bgpFilterYaml(clusterId, name);
    }

    /** 创建 BGPFilter。 */
    public BgpFilterDTO createBgpFilter(BgpFilterDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "创建 BGP 过滤器");
        return k8s.createBgpFilter(dto);
    }

    /** 更新 BGPFilter。 */
    public BgpFilterDTO updateBgpFilter(BgpFilterDTO dto) {
        requireApi(dto.getClusterId(), CalicoApi.V3, "更新 BGP 过滤器");
        return k8s.updateBgpFilter(dto);
    }

    /**
     * 删除 BGPFilter。
     *
     * @param clusterId 目标集群标识
     * @param name 目标名称
     */
    public void deleteBgpFilter(String clusterId, String name) {
        k8s.deleteBgpFilter(clusterId, name);
    }

    // ==================== BGP 编辑器下拉候选（降级：源不可用 → 空候选，不阻塞表单） ====================

    /**
     * BGP 编辑器下拉候选（namespaces / workloads；只读）。
     *
     * @param clusterId 目标集群标识
     */
    public CalicoFormOptionDTO formOptions(String clusterId) {
        CalicoFormOptionDTO options = safe(() -> k8s.calicoFormOptions(clusterId));
        return options != null ? options : new CalicoFormOptionDTO();
    }

    /** 某命名空间下的 Secret 引用候选（级联第二级）；失败降级空列表。 */
    public List<SecretRefOptionDTO> secretOptions(String clusterId, String namespace) {
        List<SecretRefOptionDTO> options = safe(() -> k8s.calicoSecretOptions(clusterId, namespace));
        return options != null ? options : List.of();
    }

    // ==================== IPAM 派生查询（降级 + TTL 缓存） ====================

    /**
     * 汇总指定地址池的 IPAM 用量。
     *
     * @param clusterId 目标集群标识
     * @param poolName 要汇总地址用量的 Calico 地址池名称
     */
    public PoolIpamSummaryDTO ipamSummary(String clusterId, String poolName) {
        requireApi(clusterId, CalicoApi.IPAM, "查询 Calico IPAM");
        return cache.get("calico:summary:" + clusterId + ":" + poolName, CACHE_TTL, SUMMARY_TYPE, () -> safe(
                () -> k8s.ipamSummary(clusterId, poolName)));
    }

    /**
     * 已物化块表（可选按池 / 关键字过滤）。
     *
     * @param clusterId 目标集群标识
     * @param poolName 可选的地址池名称，用于限定地址块范围
     * @param search 可选的节点名称或地址块 CIDR 关键字
     */
    public List<IpamBlockStatDTO> ipamBlocks(String clusterId, String poolName, String search) {
        requireApi(clusterId, CalicoApi.IPAM, "查询 Calico IPAM");
        return cache.get("calico:blocks:" + clusterId + ":" + poolName + ":" + (search == null ? "" : search),
                CACHE_TTL, BLOCKS_TYPE, () -> safe(() -> k8s.ipamBlocks(clusterId, poolName, search)));
    }

    /**
     * 检查单个地址或整个网段是否既未被分配也未被保留。
     *
     * @param clusterId 目标集群标识
     * @param cidrOrIp 要查询的单个 IP 地址或 CIDR 网段
     */
    public Boolean ipamIsFree(String clusterId, String cidrOrIp) {
        requireApi(clusterId, CalicoApi.IPAM, "查询 Calico IPAM");
        return cache.get("calico:isfree:" + clusterId + ":" + cidrOrIp, CACHE_TTL, BOOL_TYPE, () -> safe(
                () -> k8s.ipamIsFree(clusterId, cidrOrIp)));
    }

    /**
     * 按地址池顺序分页查询未认领的块，块内仍可能包含保留地址。
     *
     * @param clusterId 目标集群标识
     * @param poolName 待查询的地址池名称
     * @param offset 从头跳过的未认领块数量
     * @param limit 本页最多返回的未认领块数量
     */
    public List<String> ipamNextFreeBlocks(String clusterId, String poolName, int offset, int limit) {
        requireApi(clusterId, CalicoApi.IPAM, "查询 Calico IPAM");
        return cache.get("calico:nextfree:" + clusterId + ":" + poolName + ":" + offset + ":" + limit,
                CACHE_TTL, STRING_LIST_TYPE, () -> safe(
                        () -> k8s.ipamNextFreeBlocks(clusterId, poolName, offset, limit)));
    }

    /**
     * 列出块内可分配地址的状态。未物化的块仍按保留区间区分保留和空闲地址。
     *
     * @param clusterId 目标集群标识
     * @param cidr 要逐个展开可分配地址的块 CIDR
     */
    public List<IpamIpDetailDTO> ipamBlockIps(String clusterId, String cidr) {
        requireApi(clusterId, CalicoApi.IPAM, "查询 Calico IPAM");
        return cache.get("calico:blockips:" + clusterId + ":" + cidr, CACHE_TTL, IP_DETAIL_TYPE, () -> safe(
                () -> k8s.ipamBlockIps(clusterId, cidr)));
    }

    /** 删除守卫用：绕过缓存取新鲜汇总；失败降级 null（由调用方保守处理）。 */
    private PoolIpamSummaryDTO freshSummary(String clusterId, String poolName) {
        return safe(() -> k8s.ipamSummary(clusterId, poolName));
    }

    /** 某源不可用 → null + warn，不抛错（前端「—」降级）。仅缓存成功结果，失败下次重试。 */
    private <T> T safe(Supplier<T> loader) {
        try {
            return loader.get();
        } catch (Exception e) {
            log.warn("Calico 派生查询降级（源不可用），异常类型={}", e.getClass().getSimpleName());
            return null;
        }
    }

    /**
     * 查询主机端点或全局网络策略时跳过缓存。后续写入时，执行面会再次读取资源并校验归属和版本。
     *
     * @param type 主机端点或全局网络策略
     * @param query 包含目标集群的查询条件
     * @return 目标集群中该类型资源的当前配置
     */
    public List<CalicoPolicyResourceDTO> listPolicies(CalicoPolicyKind type, CalicoPolicyResourceDTO query) {
        return k8s.listPolicies(type, query);
    }

    /**
     * 读取指定的 Calico 全局网络策略或主机端点。
     *
     * @param type 要操作的 Calico 资源类型，区分全局网络策略和主机端点
     * @param clusterId 目标集群标识
     * @param name 目标资源名称
     */
    public CalicoPolicyResourceDTO getPolicy(CalicoPolicyKind type, String clusterId, String name) {
        return k8s.getPolicy(type, clusterId, name);
    }

    /**
     * 导出 Calico 全局网络策略或主机端点的 YAML 清单。
     *
     * @param type 要操作的 Calico 资源类型，区分全局网络策略和主机端点
     * @param clusterId 目标集群标识
     * @param name 目标资源名称
     */
    public String policyYaml(CalicoPolicyKind type, String clusterId, String name) {
        return k8s.policyYaml(type, clusterId, name);
    }

    /** 创建网络策略。 */
    public CalicoPolicyResourceDTO createPolicy(CalicoPolicyKind type, CalicoPolicyResourceDTO body) {
        requireApi(body.getClusterId(), CalicoApi.POLICY, "创建网络策略或主机端点");
        return k8s.createPolicy(type, body);
    }

    /** 更新网络策略。 */
    public CalicoPolicyResourceDTO updatePolicy(CalicoPolicyKind type, CalicoPolicyResourceDTO body) {
        requireApi(body.getClusterId(), CalicoApi.POLICY, "更新网络策略或主机端点");
        return k8s.updatePolicy(type, body);
    }

    /**
     * 按资源版本删除 Calico 全局网络策略或主机端点。
     *
     * @param type 要操作的 Calico 资源类型，区分全局网络策略和主机端点
     * @param clusterId 目标集群标识
     * @param name 目标资源名称
     * @param resourceVersion 资源版本
     */
    public void deletePolicy(CalicoPolicyKind type, String clusterId, String name, String resourceVersion) {
        k8s.deletePolicy(type, clusterId, name, resourceVersion);
    }
}
