package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.mapper.system.PlatformIngressPortMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.install.InstallHistory;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.platformapi.components.IngressPortPool;
import com.coding.platformapi.k8s.K8sAppClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 应用网关端口池的分配（spec §5.2）。
 *
 * <ul>
 *   <li>只分配<b>网关 Service 上已声明</b>的端口：用了未声明的端口，整个 Gateway 会变成
 *       {@code Programmed=False / AddressNotUsable}（2026-11-08 实测）；</li>
 *   <li>一个服务一个端口，分配后锁定：重复保存返回原端口，发布时更新协议；</li>
 *   <li>释放后冷却 10 分钟才复用，避免客户端还连着旧服务；</li>
 *   <li>并发靠 {@code (cluster_id, port)} 唯一键兜底：撞了换下一个端口，最多 3 次。</li>
 * </ul>
 */
@Service
public class IngressPortService {

    public static final String GATEWAY_NAMESPACE = "istio-system";
    public static final String GATEWAY_SERVICE = "external-gateway";
    /** 仅用于端口池的 HTTPS 草稿标记，发布前不下发到 ListenerSet。 */
    public static final String HTTPS_RESERVED = "HTTPS_R";

    static final Duration COOLDOWN = Duration.ofMinutes(10);
    private static final int MAX_ATTEMPTS = 3;
    /** 一个 ListenerSet 最多 64 条 listener（Gateway API 上限） */
    public static final int MAX_LISTENERS_PER_NAMESPACE = 64;

    /**
     * 端口区间（闭区间）
     *
     * @param from 起始端口
     * @param to 结束端口
     */
    public record PortRange(int from, int to) {
        /** 判断端口是否落在包含两个端点的范围内。 */
        public boolean contains(int port) {
            return port >= from && port <= to;
        }

        /** 计算可选端口总数，起止端口都计入。 */
        public int size() {
            return to - from + 1;
        }
    }

    private final PlatformIngressPortMapper mapper;
    private final K8sAppClient components;
    private final PlatformComponentOperationMapper operations;
    private final Clock clock;

    /**
     * 使用系统时钟记录端口分配和释放时间，并据此判断已释放端口是否结束冷却。
     *
     * @param mapper 维护网关端口的占用及释放记录
     * @param components 查询网关 Service 实际声明的端口
     * @param operations 核对 Istio 变更状态并读取最近成功的安装记录
     */
    @Autowired
    public IngressPortService(PlatformIngressPortMapper mapper, K8sAppClient components,
                              PlatformComponentOperationMapper operations) {
        this(mapper, components, operations, Clock.systemDefaultZone());
    }

    IngressPortService(PlatformIngressPortMapper mapper, K8sAppClient components,
                       PlatformComponentOperationMapper operations, Clock clock) {
        this.mapper = mapper;
        this.components = components;
        this.operations = operations;
        this.clock = clock;
    }

    /**
     * 集群当前生效的应用端口池（istio 组件「上次成功」的 values 快照）；没装 / 停用返回 null。
     * 以成功记录为准：只有成功下发的范围才真的声明在网关 Service 上。
     */
    public PortRange currentPool(String clusterId) {
        // 组件变更进行中：网关 Service 的端口可能正在缩，这时分出去的端口可能落进被删的段（终审 I5）
        if (operations.countRunning(clusterId, "istio") > 0) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "Istio 组件正在变更，暂不能分配网关端口，请等组件操作完成后重试");
        }
        // 卸载记录即使附带旧快照，也不再提供可分配的网关端口。
        PlatformComponentOperation last = InstallHistory.installation(operations.selectLatestSuccess(clusterId, "istio"));
        return last == null ? null : IngressPortPool.fromSnapshot(last.getValuesSnapshot());
    }

    /** 发布 PRECHECK 用：协议以快照为准，切换协议不换端口。 */
    public int allocate(String clusterId, String namespace, String appId, String serviceKey,
                        String protocol, PortRange pool) {
        validateProtocol(protocol);
        Claim claim = claim(clusterId, namespace, PlatformIngressPort.OWNER_APP, appId, serviceKey, protocol, pool);
        PlatformIngressPort held = claim.row();
        // 含并发保存先锁定了端口的情形：按发布快照激活预留端口。
        if (!claim.created() && !protocol.equals(held.getProtocol())) {
            held.setProtocol(protocol);
            held.setUpdatedAt(Date.from(clock.instant()));
            if (mapper.updateProtocol(held) == 0) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "网关端口归属已变化，请重试发布");
            }
        }
        return held.getPort();
    }

    /**
     * 保存只锁定端口，不改线上协议。新 HTTPS 草稿仅预留端口，避免其他服务同步时提前下发。
     *
     * @return true = 这次新分配的（保存失败时调用方要把它放掉）；false = 原本就有 / 并发请求先分到了
     */
    public boolean lock(String clusterId, String namespace, String appId, String serviceKey,
                        String protocol, PortRange pool) {
        return lock(clusterId, namespace, PlatformIngressPort.OWNER_APP, appId, serviceKey, protocol, pool);
    }

    /** 中间件端点也从同一个池里分配。 */
    public boolean lock(String clusterId, String namespace, String ownerKind, String ownerId, String key,
                        String protocol, PortRange pool) {
        validateProtocol(protocol);
        String reserved = "HTTPS".equals(protocol) ? HTTPS_RESERVED : protocol;
        return claim(clusterId, namespace, ownerKind, ownerId, key, reserved, pool).created();
    }

    private static void validateProtocol(String protocol) {
        if (!"HTTP".equals(protocol) && !"HTTPS".equals(protocol) && !"TCP".equals(protocol)) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "网关监听协议必须为 HTTP、HTTPS 或 TCP");
        }
    }

    /**
     * 端口占用记录及其是否为本次新增。
     *
     * @param row 入口端口占用记录
     * @param created 是否为本次新增
     */
    private record Claim(PlatformIngressPort row, boolean created) {
    }

    private Claim existingClaim(String clusterId, String namespace, String appId, String key) {
        PlatformIngressPort held = mapper.selectActiveByService(appId, key);
        if (held == null) {
            return null;
        }
        if (!clusterId.equals(held.getClusterId()) || !namespace.equals(held.getNamespace())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "网关端口与应用所在集群或命名空间不一致");
        }
        return new Claim(held, false);
    }

    /**
     * 核对端口占用和归属，登记本次入口端口申请。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     * @param appId 应用标识
     */
    private Claim claim(String clusterId, String namespace, String ownerKind, String appId, String serviceKey,
                        String protocol, PortRange pool) {
        Claim held = existingClaim(clusterId, namespace, appId, serviceKey);
        if (held != null) {
            return held;
        }
        Date now = Date.from(clock.instant());
        List<PlatformIngressPort> inNamespace = mapper.selectActiveByNamespace(clusterId, namespace);
        if (inNamespace != null && inNamespace.size() >= MAX_LISTENERS_PER_NAMESPACE) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "命名空间 " + namespace
                    + " 的网关端口已达上限 " + MAX_LISTENERS_PER_NAMESPACE + " 个（一个 ListenerSet 最多 "
                    + MAX_LISTENERS_PER_NAMESPACE + " 条 listener），请改用 NodePort 或把服务拆到别的命名空间");
        }
        Set<Integer> declared = new HashSet<>(components.servicePorts(clusterId, GATEWAY_NAMESPACE, GATEWAY_SERVICE));
        Map<Integer, PlatformIngressPort> byPort = new HashMap<>();
        for (PlatformIngressPort r : mapper.selectByCluster(clusterId)) {
            byPort.put(r.getPort(), r);
        }
        Instant cutoff = clock.instant().minus(COOLDOWN);
        Claim previous = reclaimPrevious(byPort, declared, pool, namespace, ownerKind, appId, serviceKey, protocol, now);
        if (previous != null) {
            return previous;
        }
        Set<Integer> tried = new HashSet<>();
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            // 每轮从最低端口开始找，只尝试网关已声明且本轮分配尚未尝试的端口。
            Integer candidate = nextCandidate(pool, declared, tried, byPort, cutoff);
            if (candidate == null && attempt == 0) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "端口池已用完（" + pool.from() + "-" + pool.to() + "），请在 Istio 组件编辑里扩大应用端口池");
            }
            if (candidate == null) {
                break;
            }
            tried.add(candidate);
            PlatformIngressPort existing = byPort.get(candidate);
            PlatformIngressPort rec = new PlatformIngressPort();
            rec.setClusterId(clusterId);
            rec.setPort(candidate);
            rec.setNamespace(namespace);
            rec.setAppId(appId);
            rec.setServiceKey(serviceKey);
            rec.setOwnerKind(ownerKind);
            rec.setProtocol(protocol);
            rec.setCreatedAt(now);
            rec.setUpdatedAt(now);
            // 同服务并发分配时沿用已经成功的记录，端口被其他服务占用时继续下一轮。
            Claim claimed = tryClaim(rec, existing, cutoff);
            if (claimed != null) {
                return claimed;
            }
        }
        throw new CloudPlatformException(EnumResponseType.ERROR, "端口分配冲突，请稍后重试");
    }

    /** 保留端口池顺序和本次分配开始时计算的冷却截止时间。 */
    private static Integer nextCandidate(PortRange pool, Set<Integer> declared, Set<Integer> tried,
                                         Map<Integer, PlatformIngressPort> byPort, Instant cutoff) {
        for (int p = pool.from(); p <= pool.to(); p++) {
            if (!declared.contains(p) || tried.contains(p)) {
                continue;
            }
            PlatformIngressPort port = byPort.get(p);
            if (port == null || reusable(port, cutoff)) {
                return p;
            }
        }
        return null;
    }

    /** 新增与冷却后重新启用共用原事务。仅唯一键冲突触发同服务回查，其他异常继续抛出。 */
    private Claim tryClaim(PlatformIngressPort rec, PlatformIngressPort existing, Instant cutoff) {
        String clusterId = rec.getClusterId();
        String namespace = rec.getNamespace();
        String appId = rec.getAppId();
        String serviceKey = rec.getServiceKey();
        try {
            if (existing == null) {
                mapper.insert(rec);
                return new Claim(rec, true);
            }
            rec.setId(existing.getId());
            rec.setCooldownCutoff(Date.from(cutoff));
            return mapper.reactivate(rec) > 0 ? new Claim(rec, true) : null;
        } catch (DuplicateKeyException e) {
            return existingClaim(clusterId, namespace, appId, serviceKey);
        }
    }

    /**
     * 下线再上线 / 改回网关方式：这个服务上次用的端口若还没被别人拿走（RELEASED 行的归属仍是它），
     * 直接拿回、不受冷却限制 —— 冷却是防「别的服务」接到旧客户端，自己拿回没有这个问题。地址因此不变。
     */
    private Claim reclaimPrevious(Map<Integer, PlatformIngressPort> byPort, Set<Integer> declared, PortRange pool,
                                  String namespace, String ownerKind, String appId, String serviceKey,
                                  String protocol, Date now) {
        // 只在当前端口池内且入口 Service 仍声明的端口中，选择该服务最近释放的一个。
        PlatformIngressPort last = byPort.values().stream()
                .filter(r -> PlatformIngressPort.RELEASED.equals(r.getStatus()))
                .filter(r -> appId.equals(r.getAppId()) && serviceKey.equals(r.getServiceKey()))
                .filter(r -> pool.contains(r.getPort()) && declared.contains(r.getPort()))
                .max(Comparator.comparing(r -> r.getReleasedAt() == null ? new Date(0) : r.getReleasedAt()))
                .orElse(null);
        if (last == null) {
            return null;
        }
        PlatformIngressPort rec = new PlatformIngressPort();
        rec.setId(last.getId());
        rec.setClusterId(last.getClusterId());
        rec.setPort(last.getPort());
        rec.setNamespace(namespace);
        rec.setAppId(appId);
        rec.setServiceKey(serviceKey);
        rec.setOwnerKind(ownerKind);
        rec.setProtocol(protocol);
        rec.setUpdatedAt(now);
        // released_at < now+1s 恒成立：跳过冷却，但仍要求行还是 RELEASED（并发被抢走则走常规分配）
        rec.setCooldownCutoff(Date.from(clock.instant().plusSeconds(1)));
        try {
            return mapper.reactivate(rec) > 0 ? new Claim(rec, true) : null;
        } catch (DuplicateKeyException e) {
            return existingClaim(last.getClusterId(), namespace, appId, serviceKey);
        }
    }

    private static boolean reusable(PlatformIngressPort r, Instant cutoff) {
        return PlatformIngressPort.RELEASED.equals(r.getStatus()) && r.getReleasedAt() != null
                && r.getReleasedAt().toInstant().isBefore(cutoff);
    }

    /** 服务当前锁定的端口；没有返回 null */
    public Integer portOf(String appId, String serviceKey) {
        PlatformIngressPort r = mapper.selectActiveByService(appId, serviceKey);
        return r == null ? null : r.getPort();
    }

    /**
     * 释放已登记的入口端口。
     *
     * @param appId 应用标识
     * @param serviceKey 应用内的服务键，与应用标识一起定位要释放的入口端口
     */
    public void release(String appId, String serviceKey) {
        mapper.releaseService(appId, serviceKey, Date.from(clock.instant()));
    }

    /**
     * 释放应用关联的入口端口。
     *
     * @param appId 应用标识
     */
    public void releaseApp(String appId) {
        mapper.releaseApp(appId, Date.from(clock.instant()));
    }

    /**
     * 列出命名空间中生效的端口。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public List<PlatformIngressPort> activeInNamespace(String clusterId, String namespace) {
        return mapper.selectActiveByNamespace(clusterId, namespace);
    }

    /**
     * 列出应用当前生效的端口。
     *
     * @param appId 应用标识
     */
    public List<PlatformIngressPort> activeOfApp(String appId) {
        return mapper.selectActiveByApp(appId);
    }

    /** Istio 组件切换域名或证书时，只重新同步已有 HTTPS 监听的命名空间。 */
    public List<String> httpsNamespaces(String clusterId) {
        return mapper.selectByCluster(clusterId).stream()
                .filter(r -> PlatformIngressPort.ACTIVE.equals(r.getStatus()) && "HTTPS".equals(r.getProtocol()))
                .map(PlatformIngressPort::getNamespace)
                .distinct().sorted().toList();
    }

    /** 落在 keep 之外、仍在使用的端口（缩小端口池时拦截用） */
    public List<PlatformIngressPort> activeOutside(String clusterId, PortRange keep) {
        return mapper.selectByCluster(clusterId).stream()
                .filter(r -> PlatformIngressPort.ACTIVE.equals(r.getStatus()))
                .filter(r -> keep == null || !keep.contains(r.getPort()))
                .toList();
    }
}
