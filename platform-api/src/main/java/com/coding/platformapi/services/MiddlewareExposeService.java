package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import com.coding.common.models.middleware.MiddlewareExposeRequestDTO;
import com.coding.data.mapper.system.PlatformMiddlewareExposeMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.data.models.system.PlatformMiddlewareExpose;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.app.AppServiceFeatures;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sAppClient;
import com.coding.platformapi.k8s.K8sMiddlewareClient;
import com.coding.platformapi.middleware.MiddlewareExposure.Endpoint;
import com.coding.platformapi.middleware.MiddlewareExposure;
import com.coding.platformapi.middleware.MiddlewareProductHandler;
import com.coding.platformapi.models.MiddlewareExposeView;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 中间件对外暴露（spec 2026-11-09）：改了立即生效（中间件没有「发布」）。
 *
 * <ul>
 *   <li>网关：从应用端口池分配（owner_kind=MIDDLEWARE，appId=实例 id、serviceKey=端点 key）→ 重算命名空间
 *       ListenerSet → 下发路由。ListenerSet 下发失败时把这次新分到的端口放掉；</li>
 *   <li>NodePort：平台分配（与应用共用避让集合），存表后不变；</li>
 *   <li>离开网关：先下发新对象（删掉路由），ListenerSet 重算成功后才释放端口（同应用 I4）。</li>
 * </ul>
 */
@Slf4j
@Service
public class MiddlewareExposeService {

    static final String NONE = "NONE";

    private final PlatformMiddlewareInstanceMapper instances;
    private final MiddlewareOwnership ownership;
    private final Map<String, MiddlewareProductHandler> productHandlers;
    private final PlatformMiddlewareExposeMapper rows;
    private final IngressPortService ports;
    private final IngressListenerSync listeners;
    private final NodePortAllocator nodePorts;
    private final K8sMiddlewareClient client;
    private final K8sAppClient appClient;
    private final ComponentFeatureGuard guard;

    /**
     * 按实例产品编码查找可暴露端点。列表查询和变更校验共用处理器映射的只读副本，变更前仍须检查实例归属。
     *
     * @param instances 读取目标实例及其已保存的规格
     * @param rows 维护各端点的暴露配置
     * @param ports 分配和释放网关入口端口
     * @param listeners 同步命名空间内的网关监听器
     * @param nodePorts 选择集群内可用的 NodePort
     * @param client 下发或撤销实例的暴露配置
     * @param appClient 查询网关监听器状态
     * @param guard 检查网关暴露功能是否可用
     * @param ownership 复核实例归属
     * @param productHandlers 以产品编码为键的端点规则和鉴权提示处理器
     */
    public MiddlewareExposeService(PlatformMiddlewareInstanceMapper instances, PlatformMiddlewareExposeMapper rows,
                                   IngressPortService ports, IngressListenerSync listeners,
                                   NodePortAllocator nodePorts, K8sMiddlewareClient client,
                                   K8sAppClient appClient, ComponentFeatureGuard guard, MiddlewareOwnership ownership,
                                   Map<String, MiddlewareProductHandler> productHandlers) {
        this.productHandlers = Map.copyOf(productHandlers);
        this.ownership = ownership;
        this.instances = instances;
        this.rows = rows;
        this.ports = ports;
        this.listeners = listeners;
        this.nodePorts = nodePorts;
        this.client = client;
        this.appClient = appClient;
        this.guard = guard;
    }

    /**
     * 列出中间件对外访问配置。
     *
     * @param instanceId 要查看可暴露端点及其配置的中间件实例标识
     * @param tenantId 租户标识
     */
    public MiddlewareExposeView list(String instanceId, String tenantId) {
        PlatformMiddlewareInstance instance = require(instanceId, tenantId);
        // 列表中的端点和鉴权提醒都按同一实例编码选择产品。
        String code = instance.getCode();
        MiddlewareProductHandler product = code == null ? null : productHandlers.get(code);
        // 使用实例保存的规格确定允许对外开放的端点。
        MiddlewareExposure catalog = exposure(instance, product);
        // 鉴权提醒只用于列表展示。变更完成后重新读取列表时才检查它。
        boolean unauthenticated = product != null && product.unauthenticated(instance);
        if (catalog.unsupportedReason() != null) {
            return new MiddlewareExposeView(catalog.unsupportedReason(), null, unauthenticated, List.of());
        }
        Map<String, PlatformMiddlewareExpose> byKey = byKey(instance.getId());
        Map<String, IngressListenerSetStatusDTO.Listener> listenerStatus =
                byKey.values().stream().anyMatch(r -> PlatformMiddlewareExpose.GATEWAY.equals(r.getMode()))
                        ? listenerStatus(instance) : Map.of();
        List<MiddlewareExposeView.Endpoint> out = new ArrayList<>();
        for (Endpoint ep : catalog.endpoints()) {
            PlatformMiddlewareExpose r = byKey.get(ep.key());
            String target = ep.service() + ":" + ep.port();
            if (r == null) {
                out.add(new MiddlewareExposeView.Endpoint(ep.key(), ep.label(), target, ep.protocol(), NONE,
                        null, null, null, null));
            } else if (PlatformMiddlewareExpose.NODEPORT.equals(r.getMode())) {
                out.add(new MiddlewareExposeView.Endpoint(ep.key(), ep.label(), target, ep.protocol(),
                        PlatformMiddlewareExpose.NODEPORT, r.getNodePort(), null, null, null));
            } else {
                // 网关端口按实例和端点共同分配，同一实例的多个入口分别查询。
                Integer port = ports.portOf(instance.getId(), ep.key());
                // 通过端口推导监听名称，未分配端口时不关联监听状态。
                IngressListenerSetStatusDTO.Listener l =
                        port == null ? null : listenerStatus.get(IngressListenerSync.sectionName(port));
                // 合并监听原因和消息，查不到监听时仍保留端口并将状态留空。
                String reason = l == null ? null : (nz(l.getReason()) + " " + nz(l.getMessage())).trim();
                out.add(new MiddlewareExposeView.Endpoint(ep.key(), ep.label(), target, ep.protocol(),
                        PlatformMiddlewareExpose.GATEWAY, port,
                        l == null ? null : l.isProgrammed(), l == null ? null : l.isConflicted(),
                        reason == null || reason.isEmpty() ? null : reason));
            }
        }
        return new MiddlewareExposeView(null, gatewayUnavailable(instance.getClusterId()), unauthenticated, out);
    }

    /**
     * 更新中间件对外访问配置。
     *
     * @param instanceId 待调整访问方式的中间件实例标识
     * @param endpointKey 产品为该实例定义的可暴露端点键
     * @param mode 目标访问方式，支持 {@code GATEWAY}、{@code NODEPORT} 和 {@code NONE}，传 {@code null} 时关闭暴露
     * @param tenantId 租户标识
     */
    public MiddlewareExposeView update(String instanceId, String endpointKey, String mode, String tenantId) {
        PlatformMiddlewareInstance instance = require(instanceId, tenantId);
        // 更新前只校验端点，不提前读取列表的鉴权提醒。
        String code = instance.getCode();
        MiddlewareProductHandler product = code == null ? null : productHandlers.get(code);
        // 先按产品规则拒绝不支持的暴露，再检查端点和分配端口。
        MiddlewareExposure catalog = exposure(instance, product);
        if (catalog.unsupportedReason() != null) {
            throw error(catalog.unsupportedReason());
        }
        Endpoint ep = catalog.endpoints().stream()
                .filter(e -> e.key().equals(endpointKey)).findFirst()
                .orElseThrow(() -> error("该实例没有可暴露的端点 " + endpointKey));
        String target = mode == null ? NONE : mode.trim().toUpperCase();
        PlatformMiddlewareExpose current = byKey(instance.getId()).get(ep.key());
        boolean wasGateway = current != null && PlatformMiddlewareExpose.GATEWAY.equals(current.getMode());
        // 从网关切走时，先应用新的暴露方式，成功后再释放原网关端口。
        switch (target) {
            case PlatformMiddlewareExpose.GATEWAY -> toGateway(instance, ep);
            case PlatformMiddlewareExpose.NODEPORT -> {
                // 先应用并保存 NodePort 配置，原网关入口在切换成功后才释放。
                toNodePort(instance, ep, current);
                if (wasGateway) {
                    releaseGateway(instance, ep.key());
                }
            }
            case NONE -> {
                // 关闭暴露时，先将目标实例和端点转换为执行面撤销请求。
                client.exposeApply(request(instance, ep, NONE));
                // 执行面返回后再删除该端点的暴露记录。
                rows.deleteByKey(instance.getId(), ep.key());
                if (wasGateway) {
                    // 只有原先使用网关的端点才需要移除监听并释放端口。
                    releaseGateway(instance, ep.key());
                }
            }
            default -> throw error("不支持的暴露方式：" + mode + "（可选 不暴露 / 网关 / NodePort）");
        }
        // 重新读取暴露清单，使响应包含本次变更后的端口和实际监听状态。
        return list(instanceId, tenantId);
    }

    /** 查询与更新共用端点规则。即使找不到处理器，也先按原顺序解析台账快照。 */
    private static MiddlewareExposure exposure(PlatformMiddlewareInstance instance, MiddlewareProductHandler product) {
        Map<String, Object> spec = AppSnapshot.parseMap(instance.getSpecJson());
        return product == null ? MiddlewareExposure.unsupported("该中间件暂不支持对外暴露")
                : product.exposure(instance, spec);
    }

    /** 删实例时清理：集群对象、端口、台账行。每步失败只记日志，不挡删除 */
    public void cleanup(PlatformMiddlewareInstance instance) {
        try {
            MiddlewareExposeRequestDTO r = new MiddlewareExposeRequestDTO();
            r.setClusterId(instance.getClusterId());
            r.setNamespace(instance.getNamespace());
            r.setTenantId(instance.getTenantId());
            r.setInstanceName(instance.getName());
            client.exposeDeleteAll(r);
        } catch (RuntimeException e) {
            log.warn("删除实例 {} 的对外暴露对象失败", instance.getId(), FailureDiagnostics.diagnostic(e));
        }
        try {
            List<PlatformIngressPort> held = ports.activeOfApp(instance.getId());
            if (held != null && !held.isEmpty()) {
                listeners.syncReleasing(instance.getClusterId(), instance.getNamespace(),
                        p -> instance.getId().equals(p.getAppId()), () -> ports.releaseApp(instance.getId()));
            }
        } catch (RuntimeException e) {
            // 实例已删，端口不能挂在不存在的实例名下：照样释放（残留 listener 下次同命名空间同步时摘掉）
            ports.releaseApp(instance.getId());
            log.warn("删除实例 {} 后同步 ListenerSet 失败", instance.getId(), FailureDiagnostics.diagnostic(e));
        }
        rows.deleteByInstance(instance.getId());
    }

    private void toGateway(PlatformMiddlewareInstance instance, Endpoint ep) {
        guard.require(instance.getClusterId(), AppServiceFeatures.ROUTES, "开启网关暴露");
        IngressPortService.PortRange pool = ports.currentPool(instance.getClusterId());
        if (pool == null) {
            throw error("集群未启用应用端口池（Istio 组件编辑里配置）");
        }
        boolean created = ports.lock(instance.getClusterId(), instance.getNamespace(),
                PlatformIngressPort.OWNER_MIDDLEWARE, instance.getId(), ep.key(), ep.protocol(), pool);
        Integer port = ports.portOf(instance.getId(), ep.key());
        try {
            if (port == null) {
                throw error("网关端口分配失败，请重试");
            }
            listeners.sync(instance.getClusterId(), instance.getNamespace());
            MiddlewareExposeRequestDTO r = request(instance, ep, PlatformMiddlewareExpose.GATEWAY);
            r.setProtocol(ep.protocol());
            r.setListenerSetName(IngressListenerSync.LISTENER_SET);
            r.setSectionName(IngressListenerSync.sectionName(port));
            client.exposeApply(r);
        } catch (RuntimeException e) {
            // 这里只回收本次新占用的端口。复用已有端口时，应用失败仍保留原分配。
            if (created) {
                ports.release(instance.getId(), ep.key());
            }
            throw e;
        }
        save(instance, ep, PlatformMiddlewareExpose.GATEWAY, null);
    }

    private void toNodePort(PlatformMiddlewareInstance instance, Endpoint ep,
                            PlatformMiddlewareExpose current) {
        Integer port = current != null && PlatformMiddlewareExpose.NODEPORT.equals(current.getMode())
                ? current.getNodePort() : null;
        if (port == null) {
            // 没有旧 NodePort 可沿用时，用实际 Service 名和实例端点标识排除自身占用后分配。
            port = nodePorts.allocate(instance.getClusterId(), instance.getNamespace(),
                    objectName(instance, ep), instance.getId(), ep.key());
        }
        MiddlewareExposeRequestDTO r = request(instance, ep, PlatformMiddlewareExpose.NODEPORT);
        r.setNodePort(port);
        // 先将选定端口应用到集群，调用失败时不写入新的暴露记录。
        client.exposeApply(r);
        // 记录已经下发的端口，后续切换或重复保存时用于判断能否沿用。
        save(instance, ep, PlatformMiddlewareExpose.NODEPORT, port);
    }

    private void releaseGateway(PlatformMiddlewareInstance instance, String key) {
        // 仅移除当前实例该端点对应的监听，并通过回调释放相同归属的端口。
        listeners.syncReleasing(instance.getClusterId(), instance.getNamespace(),
                p -> instance.getId().equals(p.getAppId()) && key.equals(p.getServiceKey()),
                () -> ports.release(instance.getId(), key));
    }

    private void save(PlatformMiddlewareInstance instance, Endpoint ep, String mode,
                      Integer nodePort) {
        Date now = new Date();
        PlatformMiddlewareExpose row = new PlatformMiddlewareExpose();
        row.setInstanceId(instance.getId());
        row.setEndpointKey(ep.key());
        row.setMode(mode);
        row.setNodePort(nodePort);
        row.setCreatedAt(now);
        row.setUpdatedAt(now);
        rows.upsert(row);
    }

    private static MiddlewareExposeRequestDTO request(PlatformMiddlewareInstance instance,
                                                      Endpoint ep, String mode) {
        MiddlewareExposeRequestDTO r = new MiddlewareExposeRequestDTO();
        r.setClusterId(instance.getClusterId());
        r.setNamespace(instance.getNamespace());
        r.setTenantId(instance.getTenantId());
        r.setInstanceName(instance.getName());
        r.setEndpointKey(ep.key());
        r.setMode(mode);
        r.setServiceName(ep.service());
        r.setServicePort(ep.port());
        return r;
    }

    /** 与 k8s-server MiddlewareExposeObjects.objectName 同规则：NodePort 分配时排除自己的 Service */
    static String objectName(PlatformMiddlewareInstance instance, Endpoint ep) {
        return instance.getName() + "-expose-" + ep.key();
    }

    private Map<String, PlatformMiddlewareExpose> byKey(String instanceId) {
        Map<String, PlatformMiddlewareExpose> out = new HashMap<>();
        List<PlatformMiddlewareExpose> list = rows.selectByInstance(instanceId);
        for (PlatformMiddlewareExpose r : list == null ? List.<PlatformMiddlewareExpose>of() : list) {
            out.put(r.getEndpointKey(), r);
        }
        return out;
    }

    private Map<String, IngressListenerSetStatusDTO.Listener> listenerStatus(PlatformMiddlewareInstance instance) {
        Map<String, IngressListenerSetStatusDTO.Listener> out = new HashMap<>();
        try {
            IngressListenerSetStatusDTO st = appClient.ingressListenerSetStatus(instance.getClusterId(), instance.getNamespace(),
                    IngressListenerSync.LISTENER_SET);
            if (st != null && st.getListeners() != null) {
                st.getListeners().forEach(l -> out.put(l.getName(), l));
            }
        } catch (RuntimeException e) {
            log.debug("读取实例 {} 的 ListenerSet 状态失败，异常类型={}", instance.getId(), e.getClass().getSimpleName());
        }
        return out;
    }

    /** 网关方式当前不可用的原因；可用返回 null */
    private String gatewayUnavailable(String clusterId) {
        try {
            guard.require(clusterId, AppServiceFeatures.ROUTES, "开启网关暴露");
            if (ports.currentPool(clusterId) == null) {
                return "集群未启用应用端口池（Istio 组件编辑里配置）";
            }
            return null;
        } catch (CloudPlatformException e) {
            return e.getMessage();
        }
    }

    private PlatformMiddlewareInstance require(String instanceId, String tenantId) {
        PlatformMiddlewareInstance instance = instanceId == null ? null : tenantId == null
                ? instances.selectByPrimaryKey(instanceId) : instances.selectAccessibleById(instanceId, tenantId);
        if (instance == null || instance.getDeletedAt() != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        if (tenantId != null && !tenantId.equals(instance.getTenantId())) {
            throw error("无权操作该实例");
        }
        ownership.check(instance);
        return instance;
    }

    private static String nz(String s) {
        return s == null ? "" : s;
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
