package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ListenerSetDTO;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.k8s.K8sClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ListenerSet 业务层（只读）：透传 list / list-all / get / yaml，并给平台维护的 {@code platform-ingress}
 * 补上每条 listener 的归属（端口分配表 → 应用 / 服务）。
 *
 * <p>只补 {@code platform-ingress}：用户自建 ListenerSet 的端口与分配表无关，按端口号去配会张冠李戴。
 * 分配表里没有的 listener（同步失败留下的残留）保留端口、归属为空，页面据此标「无归属」。
 */
@Service
@RequiredArgsConstructor
public class ListenerSetService {

    private final K8sClient k8s;
    private final IngressPortService ports;
    private final PlatformApplicationMapper apps;
    private final PlatformMiddlewareInstanceMapper middleware;

    /** 列出 ListenerSet。 */
    public List<ListenerSetDTO> list(ListenerSetDTO query) {
        // 为当前查询范围内的平台 ListenerSet 补充应用或中间件端口归属。
        return enrich(k8s.list(query), query.getClusterId());
    }

    /** 跨全部命名空间列出 ListenerSet（平台侧）。 */
    public List<ListenerSetDTO> listAll(ListenerSetDTO query) {
        // 跨命名空间查询仍按每个 ListenerSet 所属空间匹配端口分配。
        return enrich(k8s.listAll(query), query.getClusterId());
    }

    /**
     * 查询 ListenerSet。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public ListenerSetDTO get(String name, String tenantId, String clusterId, String namespace) {
        ListenerSetDTO d = k8s.get(dto(name, tenantId, clusterId, namespace));
        if (d == null) {
            return null;
        }
        // 详情复用列表的归属解析规则，在原对象上回填监听器信息。
        enrich(List.of(d), clusterId);
        return d;
    }

    /**
     * 查询 ListenerSet YAML（只读）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /**
     * 为监听器集合补充关联信息，同批查询复用名称缓存。
     *
     * @param clusterId 目标集群标识
     */
    private List<ListenerSetDTO> enrich(List<ListenerSetDTO> items, String clusterId) {
        if (items == null) {
            return List.of();
        }
        Map<String, Optional<String>> nameCache = new HashMap<>();
        for (ListenerSetDTO d : items) {
            boolean managed = IngressListenerSync.LISTENER_SET.equals(d.getName());
            d.setPlatformManaged(managed);
            if (!managed) {
                continue;
            }
            String cluster = d.getClusterId() != null ? d.getClusterId() : clusterId;
            Map<Integer, PlatformIngressPort> byPort = new HashMap<>();
            // 只取当前命名空间的有效端口记录，防止把同名服务的端口归属混用。
            List<PlatformIngressPort> rows = ports.activeInNamespace(cluster, d.getNamespace());
            for (PlatformIngressPort r : rows == null ? List.<PlatformIngressPort>of() : rows) {
                byPort.put(r.getPort(), r);
            }
            List<ListenerSetDTO.ListenerOwner> owners = new ArrayList<>();
            for (ListenerSetDTO.Listener l : d.getListeners() == null ? List.<ListenerSetDTO.Listener>of() : d.getListeners()) {
                ListenerSetDTO.ListenerOwner o = new ListenerSetDTO.ListenerOwner();
                o.setListenerName(l.getName());
                o.setPort(l.getPort());
                // 按所在集群、命名空间和端口查找归属。没有分配记录的监听器仍保留名称和端口。
                PlatformIngressPort r = l.getPort() == null ? null : byPort.get(l.getPort());
                if (r != null) {
                    o.setAppId(r.getAppId());
                    o.setServiceKey(r.getServiceKey());
                    boolean mw = PlatformIngressPort.OWNER_MIDDLEWARE.equals(r.getOwnerKind());
                    o.setOwnerKind(mw ? PlatformIngressPort.OWNER_MIDDLEWARE : PlatformIngressPort.OWNER_APP);
                    // 中间件端口的 appId 存放实例 ID，按归属类型选择名称查询入口。
                    nameCache.computeIfAbsent(r.getAppId(), id -> Optional.ofNullable(mw
                                    ? middlewareName(id) : appName(id)))
                            .ifPresent(o::setAppName);
                }
                owners.add(o);
            }
            d.setOwners(owners);
        }
        return items;
    }

    private String appName(String id) {
        PlatformApplication a = apps.selectById(id);
        return a == null ? null : a.getName();
    }

    /** 已删除的实例不给名字（页面显示「已删除」） */
    private String middlewareName(String id) {
        PlatformMiddlewareInstance i = middleware.selectByPrimaryKey(id);
        return i == null || i.getDeletedAt() != null ? null : i.getName();
    }

    private static ListenerSetDTO dto(String name, String tenantId, String clusterId, String namespace) {
        ListenerSetDTO d = new ListenerSetDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }
}
