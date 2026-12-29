package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.k8s.dto.IngressListenerDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetRequestDTO;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.platformapi.k8s.K8sAppClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;

/**
 * 把命名空间里所有 ACTIVE 端口整份同步成一个 ListenerSet（spec §5.3）。
 *
 * <p>一个命名空间一个 {@code platform-ingress}：同命名空间的多个应用共用它，所以每次都按分配表<b>整份</b>重建，
 * 不做增量。分配表为空时也调用 —— k8s-server 删掉 ListenerSet 并摘掉命名空间的放行标签。
 */
@Service
public class IngressListenerSync {

    public static final String LISTENER_SET = "platform-ingress";
    /** Gateway allowedListeners 的放行标签（与 ComponentInstallService.INGRESS_LISTENER_LABELS 同一个键） */
    public static final String NS_LABEL = "ingress.platform.coding/ports";
    public static final String GATEWAY_NS = IngressPortService.GATEWAY_NAMESPACE;
    public static final String GATEWAY = IngressPortService.GATEWAY_SERVICE;

    private final IngressPortService ports;
    private final K8sAppClient client;
    private final IngressNamespaceLock lock;
    private final TransactionTemplate tx;

    /**
     * 按集群和命名空间串行同步监听器。发布预检先在锁内独立预留端口，再通过事务模板更新分配记录并下发监听配置。
     *
     * @param ports 读取命名空间内有效的端口记录
     * @param client 下发网关监听器集合
     * @param lock 串行化同一集群、同一命名空间的监听器变更
     * @param transactionManager 管理分配记录更新和监听配置下发期间的数据库事务
     */
    public IngressListenerSync(IngressPortService ports, K8sAppClient client, IngressNamespaceLock lock,
                               PlatformTransactionManager transactionManager) {
        this.ports = ports;
        this.client = client;
        this.lock = lock;
        this.tx = new TransactionTemplate(transactionManager);
    }

    /** 为监听器生成分段名称。 */
    public static String sectionName(int port) {
        return "p" + port;
    }

    /** HTTPS 单独使用一个 section，避免切协议时旧 HTTPRoute 自动附着到明文监听。 */
    public static String sectionName(int port, String protocol) {
        return "HTTPS".equals(protocol) ? AppGatewayHttps.sectionName(port) : sectionName(port);
    }

    /**
     * 发布 PRECHECK：先独立预留端口，超时且无法判断集群是否已应用时也不能让其他服务复用。
     * 协议更新在锁内另起事务，整份下发成功后才提交，失败时保留上次成功的监听配置。
     */
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    public void syncAllocating(String clusterId, String namespace, Runnable reserve, Runnable allocate) {
        lock.run(clusterId, namespace, () -> {
            reserve.run();
            tx.executeWithoutResult(status -> {
                allocate.run();
                apply(clusterId, namespace, p -> false);
            });
        });
    }

    /**
     * 根据命名空间内的端口记录同步入口监听器。
     *
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void sync(String clusterId, String namespace) {
        syncReleasing(clusterId, namespace, p -> false, () -> { });
    }

    /**
     * 在命名空间锁里：按分配表整份下发，但不含 {@code leaving} 的端口；下发成功后才执行 {@code release}
     * （真正把这些端口标成 RELEASED）。下发失败抛异常、端口保持 ACTIVE —— listener 还在集群上，
     * 不能让它冷却后分给别的命名空间（终审 I4）。
     */
    public void syncReleasing(String clusterId, String namespace, Predicate<PlatformIngressPort> leaving,
                              Runnable release) {
        lock.run(clusterId, namespace, () -> {
            apply(clusterId, namespace, leaving);
            release.run();
        });
    }

    /** 根据生效的端口配置提交入口监听器集合。 */
    private void apply(String clusterId, String namespace, Predicate<PlatformIngressPort> leaving) {
        List<IngressListenerDTO> listeners = new ArrayList<>();
        for (PlatformIngressPort p : ports.activeInNamespace(clusterId, namespace)) {
            if (!clusterId.equals(p.getClusterId()) || !namespace.equals(p.getNamespace())) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "网关端口不属于当前集群或命名空间，已停止同步");
            }
            // HTTPS 预留记录只占用端口，同步时不为它创建监听器。
            if (leaving.test(p) || IngressPortService.HTTPS_RESERVED.equals(p.getProtocol())) {
                continue;
            }
            IngressListenerDTO l = new IngressListenerDTO();
            l.setName(sectionName(p.getPort(), p.getProtocol()));
            l.setPort(p.getPort());
            l.setProtocol(p.getProtocol());
            listeners.add(l);
        }
        IngressListenerSetRequestDTO req = new IngressListenerSetRequestDTO();
        req.setClusterId(clusterId);
        req.setNamespace(namespace);
        req.setName(LISTENER_SET);
        req.setParentNamespace(GATEWAY_NS);
        req.setParentName(GATEWAY);
        req.setNamespaceLabels(Map.of(NS_LABEL, "true"));
        req.setListeners(listeners);
        // 清空时 CRD 不在 = 本来就没有可删的东西
        if (!client.applyIngressListenerSet(req) && !listeners.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "集群缺少 ListenerSet CRD 或入口 Gateway，不能用网关方式暴露");
        }
    }
}
