package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.EsIndexDetailDTO;
import com.coding.common.models.middleware.EsIndexSummaryDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareIndexRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewarePasswordRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import io.fabric8.kubernetes.api.model.APIResourceList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 选择请求使用的集群身份，完成公共检查后按产品分发实例操作。
 *
 * <p>配额预检、实例读写和账号管理都通过 {@link MiddlewareClients} 选择当前视图的凭据。
 */
@Service
@Slf4j
public class MiddlewareInstanceService {

    private final MiddlewareClients clients;
    private final Map<String, MiddlewareLifecycle> lifecycles;

    /**
     * 按产品编码注册实例生命周期。Operator 适配器共用资源处理流程，Nacos 单独走 Helm 安装。
     *
     * @param clients 提供实例操作所需的集群客户端
     * @param nacos 负责 Nacos 的 Chart 安装
     * @param adapters 以自定义资源管理实例的产品适配器
     * @throws IllegalStateException 适配器的产品编码重复或占用了 Nacos 的编码
     */
    public MiddlewareInstanceService(MiddlewareClients clients,
                                     NacosChartInstaller nacos,
                                     List<MiddlewareAdapter> adapters) {
        this.clients = clients;
        // 同一产品只能有一个执行实现。各 Operator 共用流程，适配器决定具体资源。
        Map<String, MiddlewareLifecycle> registered = adapters.stream()
                .collect(Collectors.toMap(MiddlewareAdapter::code, OperatorLifecycle::new));
        // Nacos 直接安装 Chart，没有实例 CR。
        if (registered.putIfAbsent(NacosLifecycle.CODE, new NacosLifecycle(nacos)) != null) {
            throw new IllegalStateException("重复的中间件生命周期：" + NacosLifecycle.CODE);
        }
        this.lifecycles = Collections.unmodifiableMap(registered);
    }

    Set<String> codes() {
        return lifecycles.keySet();
    }

    MiddlewareLifecycle lifecycle(String code) {
        MiddlewareLifecycle lifecycle = lifecycles.get(code);
        if (lifecycle == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "不支持的中间件：" + code);
        }
        return lifecycle;
    }

    /** 创建实例。监控能力和命名空间配额检查通过后才能写入集群。 */
    public void create(MiddlewareCreateRequestDTO req) {
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        if (Boolean.TRUE.equals(req.getMetricsEnabled())) {
            // 仅开启采集时要求集群支持 ServiceMonitor。
            requireMonitoringApi(client);
        }
        // 检查 requests 和 limits，按现有产品及模式估算 Pod 数。
        MiddlewareQuota.check(client, req);
        // 按产品提交 CR 或 Helm 发布，清理边界由各自的生命周期维护。
        lifecycle(req.getCode()).create(client, req);
    }

    /** 扩容（节点数/资源）。 */
    public void scale(MiddlewareScaleRequestDTO req) {
        // 补开 Nacos 指标时，平台会带回原存储规格用于 Helm upgrade。
        boolean enableMetrics = Boolean.TRUE.equals(req.getMetricsEnabled());
        if (req.getStorageSize() != null && !req.getStorageSize().isBlank()
                && !(NacosLifecycle.CODE.equals(req.getCode()) && enableMetrics)) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "暂不支持扩容存储（PVC 扩容依赖各中间件的 Operator 能力），请重建实例或手工扩卷");
        }
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        if (enableMetrics) {
            // 补开采集与创建时需要相同的监控 API。
            requireMonitoringApi(client);
        }
        // 产品自行区分规格调整与补开采集，保留原有不支持操作的错误。
        lifecycle(req.getCode()).scale(client, req);
    }

    /** 删除实例（keepPvc=false 时连同 PVC 一起删）。 */
    public void delete(MiddlewareDeleteRequestDTO req) {
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        // keepPvc 对卷和凭据的影响随产品执行方式而定。
        lifecycle(req.getCode()).delete(client, req);
    }

    /**
     * 详情页的实时对象：CR（含 YAML）+ 该实例的 Pod / PVC / Service / 工作负载 / 凭据 Secret / 事件。
     * 查询口径与 {@link #status} 一致，避免「列表说 READY、详情说没对象」。
     *
     * <p>每块独立 try/catch：租户 SA 的 K8s RBAC 缺某一项（典型是 `events` 没在模板里）时，
     * 只把那一块记进 {@code warnings}，其余照常返回 —— 否则一个 403 会让整页变成"读不到"。
     */
    public MiddlewareInstanceLiveDTO detail(MiddlewareDetailRequestDTO req) {
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        // 主资源的选择和关联卷的匹配方式由产品确定。
        return lifecycle(req.getCode()).detail(client, req);
    }

    /** 批量读实例实时状态。 */
    public List<MiddlewareStatusResultDTO> status(MiddlewareStatusRequestDTO req) {
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        // 按请求中的实例名顺序读取同一产品的状态。
        return lifecycle(req.getCode()).status(client, req);
    }

    /**
     * 改实例的 root 口令（Milvus；实例必须已开启鉴权）。
     *
     * <p><b>顺序不能反</b>：先调 Milvus 的口令接口，成功后再写回 Secret。反过来的话，
     * Milvus 拒绝时 Secret 已经变了 —— 集群里再没有任何地方知道真实口令。
     *
     * <p>旧口令从 Secret 里读（不经过 platform-api），调用方只需要给新口令。
     */
    public void changePassword(MiddlewarePasswordRequestDTO req) {
        if (!notBlank(req.getName()) || !notBlank(req.getNamespace()) || !notBlank(req.getNewPassword())) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "改密码参数不完整");
        }
        KubernetesClient client = clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
        // 仅在 Milvus 接受新口令后更新集群 Secret。
        MilvusInstancePassword.change(client, req);
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    /**
     * ES 的索引列表（**只读**）。
     *
     * <p>为什么放在实例面而不是「资源对象」里：索引不是 K8s 对象，集群里查不到，只能问 ES 自己。
     * 身份与分配表校验走同一个 {@code accessResolver}，实例名也用 CR 名 —— 与 detail / status 同口径，
     * 免得出现「详情说实例在、索引页说实例不存在」。
     *
     * <p>不做平台侧缓存：索引是用户随时在写的东西，缓存只会让人看到过期结构；一次
     * {@code _cat/indices} 在内网是毫秒级。
     */
    public List<EsIndexSummaryDTO> indices(MiddlewareIndexRequestDTO req) {
        KubernetesClient client = clientForEs(req);
        return ElasticsearchRest.listIndices(client, req.getNamespace(), req.getName());
    }

    /** 一个索引的 mapping / settings / aliases（aliases 里带各自的 filter）。 */
    public EsIndexDetailDTO indexDetail(MiddlewareIndexRequestDTO req) {
        if (req.getIndex() == null || req.getIndex().isBlank()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少索引名");
        }
        KubernetesClient client = clientForEs(req);
        return ElasticsearchRest.indexDetail(client, req.getNamespace(), req.getName(), req.getIndex());
    }

    /** 删除一个索引（数据一并删除）。名字校验在 {@link ElasticsearchRest#deleteIndex} 里。 */
    public void deleteIndex(MiddlewareIndexRequestDTO req) {
        KubernetesClient client = clientForEs(req);
        ElasticsearchRest.deleteIndex(client, req.getNamespace(), req.getName(), req.getIndex());
    }

    /** 索引类接口的公共前置：只支持 ES，且先过访问边界。 */
    private KubernetesClient clientForEs(MiddlewareIndexRequestDTO req) {
        if (!"elasticsearch".equals(req.getCode())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "只有 Elasticsearch 实例支持索引查询");
        }
        return clients.namespaced(req.getTenantId(), req.getClusterId(), req.getNamespace());
    }

    // 租户 SA 可管理命名空间内的 ServiceMonitor，但通常无权读取集群级 CRD。
    private static void requireMonitoringApi(KubernetesClient client) {
        CustomResourceDefinitionContext monitor = MetricsResources.SERVICE_MONITOR;
        try {
            APIResourceList api = client.getApiResources(monitor.getGroup() + "/" + monitor.getVersion());
            if (api != null && api.getResources() != null && api.getResources().stream()
                    .anyMatch(r -> monitor.getPlural().equals(r.getName()))) {
                return;
            }
        } catch (RuntimeException e) {
            if (!(e instanceof KubernetesClientException kce && kce.getCode() == 404)) {
                log.warn("无法查询 ServiceMonitor API，异常类型={}", e.getClass().getSimpleName());
                throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                        "无法探测 ServiceMonitor API，请检查集群连接和访问权限后重试");
            }
        }
        throw new CloudPlatformException(EnumResponseType.OPERATION_NOT_SUPPORTED,
                "无法开启业务指标采集，集群缺少 ServiceMonitor API，请检查 Prometheus Operator 安装状态");
    }
}
