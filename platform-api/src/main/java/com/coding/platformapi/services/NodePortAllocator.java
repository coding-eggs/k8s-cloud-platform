package com.coding.platformapi.services;

import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.k8s.dto.ServiceDTO;
import com.coding.common.models.k8s.dto.ServicePortDTO;
import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.security.ServicePortPolicy;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.NodePortUseDTO;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareExposeMapper;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformMiddlewareExpose;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sAppClient;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Random;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * NodePort 暴露的端口由平台定，不交给 K8s 随机分配（spec §5.3）：本集群 nodePort 范围放开到了 1-65535，
 * 随机会落到低端口、撞节点服务端口或网关端口池段。
 *
 * <ul>
 *   <li>没填：保存时在 30000-32767 里挑一个空闲的写进期望配置，之后发布 / 回滚都不变；</li>
 *   <li>填了：查冲突——别的 Service 已经占着、或别的应用服务已经保存了同一个端口，就拒绝。</li>
 * </ul>
 * 「空闲」= 集群里所有 Service 已占用的 nodePort ∪ 同集群其他应用服务已保存（可能还没发布）的 nodePort
 * ∪ 中间件端点已分配的 nodePort，
 * 自己线上 Service 和自己台账行占着的不算。并发两次保存挑到同一个的极小概率，由发布时 K8s 报端口已占用兜底。
 * 读不到集群就让保存失败，不猜。
 */
@Slf4j
@Service
public class NodePortAllocator {

    static final int MIN = BusinessResourcePolicy.NODE_PORT_MIN;
    static final int MAX = BusinessResourcePolicy.NODE_PORT_MAX;

    private final K8sAppClient client;
    private final PlatformAppServiceMapper services;
    private final PlatformMiddlewareExposeMapper middleware;
    private final Random random;

    /**
     * 自动分配时随机选择空闲 NodePort，候选范围同时排除集群已用端口和平台记录的其他服务占用。
     *
     * @param client 查询集群实际使用的 NodePort
     * @param services 查询应用服务配置中的端口占用
     * @param middleware 查询中间件暴露配置中的端口占用
     */
    @Autowired
    public NodePortAllocator(K8sAppClient client, PlatformAppServiceMapper services,
                                PlatformMiddlewareExposeMapper middleware) {
        this(client, services, middleware, new SecureRandom());
    }

    NodePortAllocator(K8sAppClient client, PlatformAppServiceMapper services,
                         PlatformMiddlewareExposeMapper middleware, Random random) {
        this.client = client;
        this.services = services;
        this.middleware = middleware;
        this.random = random;
    }

    /**
     * 中间件端点的 NodePort：只自动分配（不提供手填）。{@code selfService} 是该端点自己的 NodePort Service 名，
     * {@code ownerId / key} 是实例 id / 端点 key —— 自己占着的不算冲突。
     */
    public int allocate(String clusterId, String namespace, String selfService, String ownerId, String key) {
        // 汇总其他对象的实际占用和台账预留，再从剩余端口中随机选择。
        return pick(usedByOthers(clusterId, namespace, selfService, ownerId, key), random);
    }

    /** @return 原 desired（非 NodePort 方式）或补 / 校验过 nodePort 的新 desired */
    public Map<String, Object> assign(PlatformApplication app, String key, Map<String, Object> desired) {
        if (!AppServiceDesired.EXPOSE_NODEPORT.equals(desired.get("expose"))) {
            return desired;
        }
        List<Reservation> reservations = reservations(app.getClusterId());
        String name = AppObjectNames.objectName(app.getSlug(), key);
        Set<Integer> used = new HashSet<>();
        for (Reservation r : reservations) {
            if (!r.matches(app.getNamespace(), name, app.getId(), key)) {
                used.add(r.port());
            }
        }
        Integer wanted = desired.get("nodePort") instanceof Number n ? n.intValue() : null;
        if (wanted != null) {
            // 仅线上同一 Service 继续使用原端口时，才允许按保留旧端口的规则校验。
            BusinessResourcePolicy.checkNodePort(wanted, retained(reservations, app, name, wanted));
            // 显式指定的端口冲突时直接报错，只有未指定端口时才从空闲集合中选择。
            if (used.contains(wanted)) {
                throw conflict("NodePort " + wanted + " 已被占用或预留，请更换端口或留空由平台分配");
            }
            return desired;
        }
        Map<String, Object> out = new LinkedHashMap<>(desired);
        out.put("nodePort", pick(used, random));
        return out;
    }

    /** 独立 Service 没有草稿台账。先预留全部手填端口，再分配空白项。 */
    public void assignService(ServiceDTO body, ServiceDTO live) {
        if (ServicePortPolicy.needsPorts(body)) {
            for (ServicePortDTO p : ServicePortPolicy.ports(body)) {
                if (p != null && p.getNodePort() == null) {
                    p.setNodePort(ServicePortPolicy.previous(live, p));
                }
            }
        }
        if (ServicePortPolicy.needsHealthPort(body) && body.getHealthCheckNodePort() == null && live != null) {
            body.setHealthCheckNodePort(live.getHealthCheckNodePort());
        }
        Set<Integer> explicit = ServicePortPolicy.validate(body, live, true);
        if (explicit.isEmpty() && !ServicePortPolicy.needsPorts(body) && !ServicePortPolicy.needsHealthPort(body)) {
            return;
        }

        Set<Integer> used = usedByOthers(body.getClusterId(), body.getNamespace(),
                live == null ? null : body.getName(), null, null);
        for (int port : explicit) {
            if (!used.add(port)) {
                throw conflict("NodePort " + port + " 已被占用或预留，请更换端口");
            }
        }
        if (ServicePortPolicy.needsPorts(body)) {
            for (ServicePortDTO p : ServicePortPolicy.ports(body)) {
                if (p.getNodePort() == null) {
                    p.setNodePort(pick(used, random));
                    used.add(p.getNodePort());
                }
            }
        }
        if (ServicePortPolicy.needsHealthPort(body) && body.getHealthCheckNodePort() == null) {
            body.setHealthCheckNodePort(pick(used, random));
        }
    }

    /** 网关端口由管理员配置，沿用集群的端口范围。一次核对整段端口池和手填端口。 */
    public void checkGatewayPorts(String clusterId, String namespace, String service,
                                  IngressPortService.PortRange pool, Set<Integer> fixed) {
        if (pool == null && fixed.isEmpty()) {
            return;
        }
        List<Integer> conflicts = usedByOthers(clusterId, namespace, service, null, null).stream()
                .filter(port -> fixed.contains(port) || (pool != null && pool.contains(port)))
                .sorted().toList();
        if (conflicts.isEmpty()) {
            return;
        }

        String ports = conflicts.stream().limit(5).map(String::valueOf)
                .collect(Collectors.joining("、"));
        if (conflicts.size() > 5) {
            ports += " 等 " + conflicts.size() + " 个端口";
        }
        throw conflict("NodePort " + ports + " 已被占用或预留，请调整应用端口池或网关端口配置");
    }

    static int pick(Set<Integer> used, Random random) {
        List<Integer> free = new ArrayList<>();
        for (int p = MIN; p <= MAX; p++) {
            if (!used.contains(p)) {
                free.add(p);
            }
        }
        if (free.isEmpty()) {
            throw error("NodePort 端口 " + MIN + "-" + MAX + " 已全部被占用");
        }
        return free.get(random.nextInt(free.size()));
    }

    /** 历史版本和自动发布不一定重新经过保存。整份快照只查一次集群及台账。 */
    public void checkRelease(PlatformApplication app, AppSnapshot snapshot) {
        List<Reservation> reservations = null;
        for (Map.Entry<String, Map<String, Object>> entry : snapshot.publishing().entrySet()) {
            if (!AppServiceDesired.EXPOSE_NODEPORT.equals(entry.getValue().get("expose"))) {
                continue;
            }
            String key = entry.getKey();
            Integer port = AppServiceDesired.nodePort(entry.getValue());
            if (port == null) {
                throw error("服务 " + key + " 尚未分配 NodePort，请先保存端口配置");
            }
            if (reservations == null) {
                reservations = reservations(app.getClusterId());
            }
            String name = AppObjectNames.objectName(app.getSlug(), key);
            // 发布前按实际占用再次核对端口，单有草稿预留不能证明可以沿用。
            BusinessResourcePolicy.checkNodePort(port, retained(reservations, app, name, port));
            if (reservations.stream().anyMatch(r -> r.port() == port && !r.matches(app.getNamespace(), name, app.getId(), key))) {
                throw conflict("服务 " + key + " 的 NodePort " + port + " 已被占用或预留，请更换端口");
            }
        }
    }

    /** 线上对象按命名空间和名称识别，未发布的预留按应用或中间件实例及端点识别。 */
    // 范围外的旧端口仅允许线上同一 Service 原样保留，草稿预留不算。
    private static boolean retained(List<Reservation> reservations, PlatformApplication app, String name, int port) {
        return reservations.stream().anyMatch(r -> r.port() == port && name.equals(r.service())
                && app.getNamespace().equals(r.namespace()));
    }

    /**
     * 节点端口的预留及其归属信息。
     *
     * @param port 预留的节点端口
     * @param namespace 命名空间名称
     * @param service 关联服务
     * @param owner 端口归属方
     * @param key 预留记录的键
     */
    private record Reservation(int port, String namespace, String service, String owner, String key) {
        boolean matches(String ns, String name, String id, String endpoint) {
            return (name != null && name.equals(service) && Objects.equals(ns, namespace))
                    || (id != null && id.equals(owner) && Objects.equals(endpoint, key));
        }
    }

    private Set<Integer> usedByOthers(String clusterId, String namespace, String selfService, String ownerId, String key) {
        Set<Integer> used = new HashSet<>();
        for (Reservation r : reservations(clusterId)) {
            if (!r.matches(namespace, selfService, ownerId, key)) {
                used.add(r.port());
            }
        }
        return used;
    }

    /** 收集目标集群中已预留的节点端口及其归属。 */
    private List<Reservation> reservations(String clusterId) {
        List<Reservation> out = new ArrayList<>();
        List<NodePortUseDTO> live;
        try {
            live = client.usedNodePorts(clusterId);
        } catch (RuntimeException e) {
            log.warn("读取集群 {} 已占用的 nodePort 失败", clusterId, FailureDiagnostics.diagnostic(e));
            throw error("读取集群已占用的 NodePort 失败，请稍后重试");
        }
        if (live == null) {
            throw error("读取集群已占用的 NodePort 失败，请稍后重试");
        }
        for (NodePortUseDTO u : live) {
            if (u.getNodePort() != null) {
                out.add(new Reservation(u.getNodePort(), u.getNamespace(), u.getName(), null, null));
            }
        }
        // 集群实际占用之外，还要计入应用期望配置和中间件暴露记录中预留的端口。
        for (PlatformAppService s : services.selectNodePortServicesInCluster(clusterId)) {
            // 解析未发布的服务草稿，只把 NodePort 暴露方式下的端口加入预留集合。
            Integer p = AppServiceDesired.nodePort(AppSnapshot.parseMap(s.getDesiredJson()));
            if (p != null) {
                out.add(new Reservation(p, null, null, s.getAppId(), s.getServiceKey()));
            }
        }
        for (PlatformMiddlewareExpose m : middleware.selectNodePortsInCluster(clusterId)) {
            if (m.getNodePort() != null) {
                out.add(new Reservation(m.getNodePort(), null, null, m.getInstanceId(), m.getEndpointKey()));
            }
        }
        return out;
    }

    private static CloudPlatformException conflict(String message) {
        return new CloudPlatformException(EnumResponseType.NODE_PORT_CONFLICT, message);
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
