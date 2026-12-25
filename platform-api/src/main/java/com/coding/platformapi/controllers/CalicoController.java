package com.coding.platformapi.controllers;

import com.coding.common.audit.AuditAction;
import com.coding.common.audit.Auditable;
import com.coding.common.models.k8s.dto.IpamBlockStatDTO;
import com.coding.common.models.k8s.dto.IpamIpDetailDTO;
import com.coding.common.models.k8s.dto.BgpConfigurationDTO;
import com.coding.common.models.k8s.dto.BgpFilterDTO;
import com.coding.common.models.k8s.dto.BgpPeerDTO;
import com.coding.common.models.k8s.CalicoPolicyKind;
import com.coding.common.models.k8s.dto.CalicoPolicyResourceDTO;
import com.coding.common.models.k8s.dto.CalicoFormOptionDTO;
import com.coding.common.models.k8s.dto.IpoolDTO;
import com.coding.common.models.k8s.dto.IpReservationDTO;
import com.coding.common.models.k8s.dto.PoolIpamSummaryDTO;
import com.coding.common.models.k8s.dto.SecretRefOptionDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.platformapi.services.CalicoService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * 网络 Calico（集群级，平台侧）：IPPool CRUD + IPAM 派生块视图。
 * <p>面向前端的顶层前缀 {@code /calico/**}；委托 {@link CalicoService}（降级 + TTL 缓存 + 删除守卫），
 * 再经 K8sCalicoClient 打 k8s-server {@code /calico/**}。每个端点须有权限行（platform:cluster:manage）或豁免，
 * 否则 PermissionCrossCheckRunner 启动 brick（见 Flyway V2026_10_03_1）。
 */
@Tag(name = "网络-Calico", description = "IPPool CRUD + IPAM 派生块视图（集群级，平台侧）")
@RestController
@RequestMapping("/calico")
@RequiredArgsConstructor
public class CalicoController {

    private final CalicoService calico;

    // ==================== IPPool CRUD ====================

    /**
     * 列出 IPPool（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 IpoolDTO 列表
     */
    @PostMapping("/ippool/list")
    @Operation(summary = "列出 IPPool（body 传 clusterId/labelSelector）")
    public ResponseData<List<IpoolDTO>> listIppools(@RequestBody IpoolDTO body) {
        return new ResponseData<>(calico.listIppools(body));
    }

    /**
     * 查询 IPPool。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 IpoolDTO
     */
    @GetMapping("/ippool/{name}")
    @Operation(summary = "查询 IPPool")
    public ResponseData<IpoolDTO> getIppool(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getIppool(clusterId, name));
    }

    /**
     * 查询 IPPool YAML（只读）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/ippool/{name}/yaml")
    @Operation(summary = "查询 IPPool YAML（只读）")
    public ResponseData<String> ippoolYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.ippoolYaml(clusterId, name));
    }

    /**
     * 创建 IPPool。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 IpoolDTO
     */
    @PostMapping("/ippool")
    @Operation(summary = "创建 IPPool")
    @Auditable(action = AuditAction.IPPOOL_CREATE)
    public ResponseData<IpoolDTO> createIppool(@RequestParam String clusterId, @RequestBody IpoolDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createIppool(body));
    }

    /**
     * 更新 IPPool。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 IpoolDTO
     */
    @PutMapping("/ippool/{name}")
    @Operation(summary = "更新 IPPool")
    @Auditable(action = AuditAction.IPPOOL_UPDATE)
    public ResponseData<IpoolDTO> updateIppool(@PathVariable String name, @RequestParam String clusterId,
                                               @RequestBody IpoolDTO body) {
        body.setName(name);
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.updateIppool(body));
    }

    /**
     * 删除 IPPool（带守卫：有已分配 IP 拒绝）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/ippool/{name}")
    @Operation(summary = "删除 IPPool（带守卫：有已分配 IP 拒绝）")
    @Auditable(action = AuditAction.IPPOOL_DELETE)
    public ResponseData<Void> deleteIppool(@PathVariable String name, @RequestParam String clusterId) {
        calico.deleteIppool(clusterId, name);
        return new ResponseData<>();
    }

    // ==================== IPReservation CRUD（保留 IP） ====================

    /**
     * 列出 IPReservation（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 IpReservationDTO 列表
     */
    @PostMapping("/ipreservation/list")
    @Operation(summary = "列出 IPReservation（body 传 clusterId/labelSelector）")
    public ResponseData<List<IpReservationDTO>> listIpreervations(@RequestBody IpReservationDTO body) {
        return new ResponseData<>(calico.listIpreervations(body));
    }

    /**
     * 查询 IPReservation。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 IpReservationDTO
     */
    @GetMapping("/ipreservation/{name}")
    @Operation(summary = "查询 IPReservation")
    public ResponseData<IpReservationDTO> getIpreervation(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getIpreervation(clusterId, name));
    }

    /**
     * 查询 IPReservation YAML（只读）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/ipreservation/{name}/yaml")
    @Operation(summary = "查询 IPReservation YAML（只读）")
    public ResponseData<String> ipreservationYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.ipreservationYaml(clusterId, name));
    }

    /**
     * 创建 IPReservation（保留段）。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 IpReservationDTO
     */
    @PostMapping("/ipreservation")
    @Operation(summary = "创建 IPReservation（保留段）")
    @Auditable(action = AuditAction.IPRESERVATION_CREATE)
    public ResponseData<IpReservationDTO> createIpreervation(@RequestParam String clusterId, @RequestBody IpReservationDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createIpreervation(body));
    }

    /**
     * 更新 IPReservation（改保留段）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 IpReservationDTO
     */
    @PutMapping("/ipreservation/{name}")
    @Operation(summary = "更新 IPReservation（改保留段）")
    @Auditable(action = AuditAction.IPRESERVATION_UPDATE)
    public ResponseData<IpReservationDTO> updateIpreervation(@PathVariable String name, @RequestParam String clusterId,
                                                              @RequestBody IpReservationDTO body) {
        body.setName(name);
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.updateIpreervation(body));
    }

    /**
     * 删除 IPReservation（释放保留段）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/ipreservation/{name}")
    @Operation(summary = "删除 IPReservation（释放保留段）")
    @Auditable(action = AuditAction.IPRESERVATION_DELETE)
    public ResponseData<Void> deleteIpreervation(@PathVariable String name, @RequestParam String clusterId) {
        calico.deleteIpreervation(clusterId, name);
        return new ResponseData<>();
    }

    // ==================== IPAM 派生查询（只读） ====================

    /**
     * 池 IPAM 汇总。
     *
     * @param clusterId 目标集群标识
     * @param poolName 资源池名称
     * @return 统一响应，数据类型为 PoolIpamSummaryDTO
     */
    @GetMapping("/ipam/summary")
    @Operation(summary = "池 IPAM 汇总")
    public ResponseData<PoolIpamSummaryDTO> ipamSummary(@RequestParam String clusterId, @RequestParam String poolName) {
        return new ResponseData<>(calico.ipamSummary(clusterId, poolName));
    }

    /**
     * 已物化块表（可选按池 / 关键字过滤）。
     *
     * @param clusterId 目标集群标识
     * @param poolName 资源池名称
     * @param search 检索条件
     * @return 封装在统一响应中的 IpamBlockStatDTO 列表
     */
    @GetMapping("/ipam/blocks")
    @Operation(summary = "已物化块表（可选按池 / 关键字过滤）")
    public ResponseData<List<IpamBlockStatDTO>> ipamBlocks(@RequestParam String clusterId,
                                                           @RequestParam(required = false) String poolName,
                                                           @RequestParam(required = false) String search) {
        return new ResponseData<>(calico.ipamBlocks(clusterId, poolName, search));
    }

    /**
     * 点查某 IP/块是否空闲。
     *
     * @param clusterId 目标集群标识
     * @param cidrOrIp 网络地址段或 IP 地址
     * @return 布尔值及接口响应状态
     */
    @GetMapping("/ipam/is-free")
    @Operation(summary = "点查某 IP/块是否空闲")
    public ResponseData<Boolean> ipamIsFree(@RequestParam String clusterId, @RequestParam String cidrOrIp) {
        return new ResponseData<>(calico.ipamIsFree(clusterId, cidrOrIp));
    }

    /**
     * 下一批空闲块 CIDR（分页）。
     *
     * @param clusterId 目标集群标识
     * @param poolName 资源池名称
     * @param offset 起始偏移
     * @param limit 数量上限
     * @return 封装在统一响应中的 String 列表
     */
    @GetMapping("/ipam/next-free-blocks")
    @Operation(summary = "下一批空闲块 CIDR（分页）")
    public ResponseData<List<String>> ipamNextFreeBlocks(@RequestParam String clusterId,
                                                         @RequestParam String poolName,
                                                         @RequestParam(defaultValue = "0") int offset,
                                                         @RequestParam(defaultValue = "20") int limit) {
        return new ResponseData<>(calico.ipamNextFreeBlocks(clusterId, poolName, offset, limit));
    }

    /**
     * 单块 per-IP（未物化合成全 free）。
     *
     * @param clusterId 目标集群标识
     * @param cidr 网络地址段
     * @return 封装在统一响应中的 IpamIpDetailDTO 列表
     */
    @GetMapping("/ipam/block-ips")
    @Operation(summary = "单块 per-IP（未物化合成全 free）")
    public ResponseData<List<IpamIpDetailDTO>> ipamBlockIps(@RequestParam String clusterId, @RequestParam String cidr) {
        return new ResponseData<>(calico.ipamBlockIps(clusterId, cidr));
    }

    // ==================== BGP*（CRUD；Configuration 写仅平台管理员，code platform:bgp:config:manage） ====================

    /**
     * 列出 BGPConfiguration（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 BgpConfigurationDTO 列表
     */
    @PostMapping("/bgpconfiguration/list")
    @Operation(summary = "列出 BGPConfiguration（body 传 clusterId/labelSelector）")
    public ResponseData<List<BgpConfigurationDTO>> listBgpConfigurations(@RequestBody BgpConfigurationDTO body) {
        return new ResponseData<>(calico.listBgpConfigurations(body));
    }

    /**
     * 查询 BGPConfiguration。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 BgpConfigurationDTO
     */
    @GetMapping("/bgpconfiguration/{name}")
    @Operation(summary = "查询 BGPConfiguration")
    public ResponseData<BgpConfigurationDTO> getBgpConfiguration(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getBgpConfiguration(clusterId, name));
    }

    /**
     * 查询 BGPConfiguration YAML（只读）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/bgpconfiguration/{name}/yaml")
    @Operation(summary = "查询 BGPConfiguration YAML（只读）")
    public ResponseData<String> bgpConfigurationYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.bgpConfigurationYaml(clusterId, name));
    }

    /**
     * 创建 BGPConfiguration（仅平台管理员）。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 BgpConfigurationDTO
     */
    @PostMapping("/bgpconfiguration")
    @Operation(summary = "创建 BGPConfiguration（仅平台管理员）")
    @Auditable(action = AuditAction.BGPCONFIGURATION_CREATE)
    public ResponseData<BgpConfigurationDTO> createBgpConfiguration(@RequestParam String clusterId,
                                                                    @RequestBody BgpConfigurationDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createBgpConfiguration(body));
    }

    /**
     * 更新 BGPConfiguration（仅平台管理员）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 BgpConfigurationDTO
     */
    @PutMapping("/bgpconfiguration/{name}")
    @Operation(summary = "更新 BGPConfiguration（仅平台管理员）")
    @Auditable(action = AuditAction.BGPCONFIGURATION_UPDATE)
    public ResponseData<BgpConfigurationDTO> updateBgpConfiguration(@PathVariable String name, @RequestParam String clusterId,
                                                                    @RequestBody BgpConfigurationDTO body) {
        body.setClusterId(clusterId);
        body.setName(name);
        return new ResponseData<>(calico.updateBgpConfiguration(body));
    }

    /**
     * 删除 BGPConfiguration（仅平台管理员）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/bgpconfiguration/{name}")
    @Operation(summary = "删除 BGPConfiguration（仅平台管理员）")
    @Auditable(action = AuditAction.BGPCONFIGURATION_DELETE)
    public ResponseData<Void> deleteBgpConfiguration(@PathVariable String name, @RequestParam String clusterId) {
        calico.deleteBgpConfiguration(clusterId, name);
        return new ResponseData<>();
    }

    /**
     * 列出 BGPPeer（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 BgpPeerDTO 列表
     */
    @PostMapping("/bgppeer/list")
    @Operation(summary = "列出 BGPPeer（body 传 clusterId/labelSelector）")
    public ResponseData<List<BgpPeerDTO>> listBgpPeers(@RequestBody BgpPeerDTO body) {
        return new ResponseData<>(calico.listBgpPeers(body));
    }

    /**
     * 查询 BGPPeer。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 BgpPeerDTO
     */
    @GetMapping("/bgppeer/{name}")
    @Operation(summary = "查询 BGPPeer")
    public ResponseData<BgpPeerDTO> getBgpPeer(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getBgpPeer(clusterId, name));
    }

    /**
     * 查询 BGPPeer YAML（只读）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/bgppeer/{name}/yaml")
    @Operation(summary = "查询 BGPPeer YAML（只读）")
    public ResponseData<String> bgpPeerYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.bgpPeerYaml(clusterId, name));
    }

    /**
     * 创建 BGPPeer。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 BgpPeerDTO
     */
    @PostMapping("/bgppeer")
    @Operation(summary = "创建 BGPPeer")
    @Auditable(action = AuditAction.BGPPEER_CREATE)
    public ResponseData<BgpPeerDTO> createBgpPeer(@RequestParam String clusterId, @RequestBody BgpPeerDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createBgpPeer(body));
    }

    /**
     * 更新 BGPPeer。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 BgpPeerDTO
     */
    @PutMapping("/bgppeer/{name}")
    @Operation(summary = "更新 BGPPeer")
    @Auditable(action = AuditAction.BGPPEER_UPDATE)
    public ResponseData<BgpPeerDTO> updateBgpPeer(@PathVariable String name, @RequestParam String clusterId,
                                                  @RequestBody BgpPeerDTO body) {
        body.setClusterId(clusterId);
        body.setName(name);
        return new ResponseData<>(calico.updateBgpPeer(body));
    }

    /**
     * 删除 BGPPeer。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/bgppeer/{name}")
    @Operation(summary = "删除 BGPPeer")
    @Auditable(action = AuditAction.BGPPEER_DELETE)
    public ResponseData<Void> deleteBgpPeer(@PathVariable String name, @RequestParam String clusterId) {
        calico.deleteBgpPeer(clusterId, name);
        return new ResponseData<>();
    }

    /**
     * 列出 BGPFilter（body 传 clusterId/labelSelector）。
     *
     * @param body 请求体
     * @return 封装在统一响应中的 BgpFilterDTO 列表
     */
    @PostMapping("/bgpfilter/list")
    @Operation(summary = "列出 BGPFilter（body 传 clusterId/labelSelector）")
    public ResponseData<List<BgpFilterDTO>> listBgpFilters(@RequestBody BgpFilterDTO body) {
        return new ResponseData<>(calico.listBgpFilters(body));
    }

    /**
     * 查询 BGPFilter。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 BgpFilterDTO
     */
    @GetMapping("/bgpfilter/{name}")
    @Operation(summary = "查询 BGPFilter")
    public ResponseData<BgpFilterDTO> getBgpFilter(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getBgpFilter(clusterId, name));
    }

    /**
     * 查询 BGPFilter YAML（只读）。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/bgpfilter/{name}/yaml")
    @Operation(summary = "查询 BGPFilter YAML（只读）")
    public ResponseData<String> bgpFilterYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.bgpFilterYaml(clusterId, name));
    }

    /**
     * 创建 BGPFilter。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 BgpFilterDTO
     */
    @PostMapping("/bgpfilter")
    @Operation(summary = "创建 BGPFilter")
    @Auditable(action = AuditAction.BGPFILTER_CREATE)
    public ResponseData<BgpFilterDTO> createBgpFilter(@RequestParam String clusterId, @RequestBody BgpFilterDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createBgpFilter(body));
    }

    /**
     * 更新 BGPFilter。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 BgpFilterDTO
     */
    @PutMapping("/bgpfilter/{name}")
    @Operation(summary = "更新 BGPFilter")
    @Auditable(action = AuditAction.BGPFILTER_UPDATE)
    public ResponseData<BgpFilterDTO> updateBgpFilter(@PathVariable String name, @RequestParam String clusterId,
                                                      @RequestBody BgpFilterDTO body) {
        body.setClusterId(clusterId);
        body.setName(name);
        return new ResponseData<>(calico.updateBgpFilter(body));
    }

    /**
     * 删除 BGPFilter。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/bgpfilter/{name}")
    @Operation(summary = "删除 BGPFilter")
    @Auditable(action = AuditAction.BGPFILTER_DELETE)
    public ResponseData<Void> deleteBgpFilter(@PathVariable String name, @RequestParam String clusterId) {
        calico.deleteBgpFilter(clusterId, name);
        return new ResponseData<>();
    }

    /**
     * BGP 编辑器下拉候选（namespaces / workloads；只读）。
     *
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 CalicoFormOptionDTO
     */
    @PostMapping("/form-options")
    @Operation(summary = "BGP 编辑器下拉候选（namespaces / workloads；只读）")
    public ResponseData<CalicoFormOptionDTO> formOptions(@RequestParam String clusterId) {
        return new ResponseData<>(calico.formOptions(clusterId));
    }

    /**
     * 某命名空间下的 Secret 引用候选（name + data keys；级联第二级，只读）。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @return 封装在统一响应中的 SecretRefOptionDTO 列表
     */
    @GetMapping("/form-options/secrets")
    @Operation(summary = "某命名空间下的 Secret 引用候选（name + data keys；级联第二级，只读）")
    public ResponseData<List<SecretRefOptionDTO>> secretOptions(@RequestParam String clusterId,
                                                                @RequestParam String namespace) {
        return new ResponseData<>(calico.secretOptions(clusterId, namespace));
    }

    // ==================== GlobalNetworkPolicy ====================

    /**
     * 列出 GlobalNetworkPolicy。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 CalicoPolicyResourceDTO 列表
     */
    @PostMapping("/globalnetworkpolicy/list")
    @Operation(summary = "列出 GlobalNetworkPolicy")
    public ResponseData<List<CalicoPolicyResourceDTO>> listGlobalNetworkPolicies(@RequestBody CalicoPolicyResourceDTO query) {
        return new ResponseData<>(calico.listPolicies(CalicoPolicyKind.GLOBAL_NETWORK_POLICY, query));
    }

    /**
     * 查看 GlobalNetworkPolicy。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @GetMapping("/globalnetworkpolicy/{name}")
    @Operation(summary = "查看 GlobalNetworkPolicy")
    public ResponseData<CalicoPolicyResourceDTO> getGlobalNetworkPolicy(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getPolicy(CalicoPolicyKind.GLOBAL_NETWORK_POLICY, clusterId, name));
    }

    /**
     * 查看 GlobalNetworkPolicy YAML。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/globalnetworkpolicy/{name}/yaml")
    @Operation(summary = "查看 GlobalNetworkPolicy YAML")
    public ResponseData<String> getGlobalNetworkPolicyYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.policyYaml(CalicoPolicyKind.GLOBAL_NETWORK_POLICY, clusterId, name));
    }

    /**
     * 创建 GlobalNetworkPolicy。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @PostMapping("/globalnetworkpolicy")
    @Operation(summary = "创建 GlobalNetworkPolicy")
    @Auditable(action = AuditAction.GLOBAL_NETWORK_POLICY_CREATE)
    public ResponseData<CalicoPolicyResourceDTO> createGlobalNetworkPolicy(@RequestParam String clusterId,
            @RequestBody CalicoPolicyResourceDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createPolicy(CalicoPolicyKind.GLOBAL_NETWORK_POLICY, body));
    }

    /**
     * 修改 GlobalNetworkPolicy。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @PutMapping("/globalnetworkpolicy/{name}")
    @Operation(summary = "修改 GlobalNetworkPolicy")
    @Auditable(action = AuditAction.GLOBAL_NETWORK_POLICY_UPDATE)
    public ResponseData<CalicoPolicyResourceDTO> updateGlobalNetworkPolicy(@PathVariable String name,
            @RequestParam String clusterId, @RequestBody CalicoPolicyResourceDTO body) {
        body.setClusterId(clusterId);
        body.setName(name);
        return new ResponseData<>(calico.updatePolicy(CalicoPolicyKind.GLOBAL_NETWORK_POLICY, body));
    }

    /**
     * 删除 GlobalNetworkPolicy。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param resourceVersion 资源版本
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/globalnetworkpolicy/{name}")
    @Operation(summary = "删除 GlobalNetworkPolicy")
    @Auditable(action = AuditAction.GLOBAL_NETWORK_POLICY_DELETE)
    public ResponseData<Void> deleteGlobalNetworkPolicy(@PathVariable String name,
            @RequestParam String clusterId, @RequestParam String resourceVersion) {
        calico.deletePolicy(CalicoPolicyKind.GLOBAL_NETWORK_POLICY, clusterId, name, resourceVersion);
        return new ResponseData<>();
    }

    // ==================== HostEndpoint ====================

    /**
     * 列出 HostEndpoint。
     *
     * @param query 查询条件
     * @return 封装在统一响应中的 CalicoPolicyResourceDTO 列表
     */
    @PostMapping("/hostendpoint/list")
    @Operation(summary = "列出 HostEndpoint")
    public ResponseData<List<CalicoPolicyResourceDTO>> listHostEndpoints(@RequestBody CalicoPolicyResourceDTO query) {
        return new ResponseData<>(calico.listPolicies(CalicoPolicyKind.HOST_ENDPOINT, query));
    }

    /**
     * 查看 HostEndpoint。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @GetMapping("/hostendpoint/{name}")
    @Operation(summary = "查看 HostEndpoint")
    public ResponseData<CalicoPolicyResourceDTO> getHostEndpoint(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.getPolicy(CalicoPolicyKind.HOST_ENDPOINT, clusterId, name));
    }

    /**
     * 查看 HostEndpoint YAML。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @return 资源的 YAML 文本
     */
    @GetMapping("/hostendpoint/{name}/yaml")
    @Operation(summary = "查看 HostEndpoint YAML")
    public ResponseData<String> getHostEndpointYaml(@PathVariable String name, @RequestParam String clusterId) {
        return new ResponseData<>(calico.policyYaml(CalicoPolicyKind.HOST_ENDPOINT, clusterId, name));
    }

    /**
     * 创建 HostEndpoint。
     *
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @PostMapping("/hostendpoint")
    @Operation(summary = "创建 HostEndpoint")
    @Auditable(action = AuditAction.HOST_ENDPOINT_CREATE)
    public ResponseData<CalicoPolicyResourceDTO> createHostEndpoint(@RequestParam String clusterId,
            @RequestBody CalicoPolicyResourceDTO body) {
        body.setClusterId(clusterId);
        return new ResponseData<>(calico.createPolicy(CalicoPolicyKind.HOST_ENDPOINT, body));
    }

    /**
     * 修改 HostEndpoint。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param body 请求体
     * @return 统一响应，数据类型为 CalicoPolicyResourceDTO
     */
    @PutMapping("/hostendpoint/{name}")
    @Operation(summary = "修改 HostEndpoint")
    @Auditable(action = AuditAction.HOST_ENDPOINT_UPDATE)
    public ResponseData<CalicoPolicyResourceDTO> updateHostEndpoint(@PathVariable String name,
            @RequestParam String clusterId, @RequestBody CalicoPolicyResourceDTO body) {
        body.setClusterId(clusterId);
        body.setName(name);
        return new ResponseData<>(calico.updatePolicy(CalicoPolicyKind.HOST_ENDPOINT, body));
    }

    /**
     * 删除 HostEndpoint。
     *
     * @param name 目标名称
     * @param clusterId 目标集群标识
     * @param resourceVersion 资源版本
     * @return 操作状态，不携带业务数据
     */
    @DeleteMapping("/hostendpoint/{name}")
    @Operation(summary = "删除 HostEndpoint")
    @Auditable(action = AuditAction.HOST_ENDPOINT_DELETE)
    public ResponseData<Void> deleteHostEndpoint(@PathVariable String name,
            @RequestParam String clusterId, @RequestParam String resourceVersion) {
        calico.deletePolicy(CalicoPolicyKind.HOST_ENDPOINT, clusterId, name, resourceVersion);
        return new ResponseData<>();
    }
}
