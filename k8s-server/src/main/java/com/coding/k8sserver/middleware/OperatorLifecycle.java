package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareDeleteRequestDTO;
import com.coding.common.models.middleware.MiddlewareDetailRequestDTO;
import com.coding.common.models.middleware.MiddlewareInstanceLiveDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusRequestDTO;
import com.coding.common.models.middleware.MiddlewareStatusResultDTO;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.Pod;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.base.CustomResourceDefinitionContext;
import io.fabric8.kubernetes.client.utils.Serialization;
import lombok.extern.slf4j.Slf4j;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static com.coding.k8sserver.middleware.MiddlewareInstanceDetails.conditionsOf;
import static com.coding.k8sserver.middleware.MiddlewareInstanceDetails.toCrView;
import static com.coding.k8sserver.middleware.MiddlewareResources.deleteMetricsResources;
import static com.coding.k8sserver.middleware.MiddlewareResources.deleteQuietly;
import static com.coding.k8sserver.middleware.MiddlewareResources.deleteSecretQuietly;
import static com.coding.k8sserver.middleware.MiddlewareResources.requireCleanupComplete;
import static com.coding.k8sserver.middleware.MiddlewareResources.secretName;
import static com.coding.k8sserver.middleware.MiddlewareResources.stripApplyMetadata;
import static com.coding.k8sserver.middleware.MiddlewareResources.writeDataSecret;
import static com.coding.k8sserver.middleware.MiddlewareResources.writeSecret;

/**
 * 直接管理实例 CR 的通用流程。每次请求独立记录已创建的资源，失败时按原边界清理。
 *
 * @param adapter 当前产品定义的资源、标签、凭据与状态规则
 */
@Slf4j
record OperatorLifecycle(MiddlewareAdapter adapter) implements MiddlewareLifecycle {

    @Override
    public void create(KubernetesClient client, MiddlewareCreateRequestDTO req) {
        List<MiddlewareAdapter.CrSpec> created = new ArrayList<>();
        // 预先确定凭据名称和鉴权数据，保持原有的补偿起点。
        String extraSecret = adapter.extraSecretName(req.getName());
        // 鉴权 Secret 与对象存储 Secret 分别命名，创建失败时按各自名称清理。
        String authSecret = adapter.authSecretName(req.getName());
        // 只有适配器声明了鉴权 Secret 才准备内容，准备阶段失败尚未进入写入补偿流程。
        Map<String, String> authData = authSecret == null ? Map.of() : adapter.authSecretData(req);
        try {
            if (adapter.usesPlatformPassword()) {
                // 使用平台初始密码的产品先写凭据，再下发引用它的资源。
                writeSecret(client, req);
            }
            if (extraSecret != null) {
                // 对象存储凭据缺失时中止创建，已写入的 Secret 走同一补偿。
                writeStorageSecret(client, req, extraSecret);
            }
            // 实例鉴权凭据（Milvus 勾了「开启鉴权」）：必须在 CR 之前落地，CR 里的 env 引用它
            if (!authData.isEmpty()) {
                writeDataSecret(client, req.getNamespace(), authSecret, authData, req.getInstanceId());
            }
            // 建 CR 也走 SSA、用平台统一的 fieldManager：否则 owner 落成 fabric8 的客户端身份，
            // 以后平台再 SSA 更新这个 CR 时，按 key 合并的列表条目（容器 / env / 端口…）删不掉。
            // 详见 {@link ServerSideApply} 的类注释。
            for (MiddlewareAdapter.CrSpec spec : adapter.buildCreate(req)) {
                client.genericKubernetesResources(spec.context())
                        .inNamespace(req.getNamespace())
                        .resource(spec.resource())
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
                // 仅记录已成功下发的资源，后续资源创建失败时据此逐个尝试回收。
                created.add(spec);
            }
            // 采集失败只撤销本次已写入的采集资源，保留业务 CR。
            createMetricsResources(client, req, created);
        } catch (RuntimeException e) {
            // 部分失败回滚：SENTINEL 是两个 CR，第二个失败时不能把第一个和 Secret 留在集群里
            created.forEach(s -> deleteQuietly(client, s.context(), req.getNamespace(),
                    s.resource().getMetadata().getName()));
            if (adapter.usesPlatformPassword()) {
                deleteSecretQuietly(client, req.getNamespace(), secretName(req));
            }
            if (extraSecret != null) {
                deleteSecretQuietly(client, req.getNamespace(), extraSecret);
            }
            if (authSecret != null) {
                deleteSecretQuietly(client, req.getNamespace(), authSecret);
            }
            throw e;
        }
    }

    private void writeStorageSecret(KubernetesClient client, MiddlewareCreateRequestDTO req, String extraSecret) {
        Map<String, String> data = adapter.extraSecretData(req);
        if (data.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR, "缺少对象存储凭据");
        }
        writeDataSecret(client, req.getNamespace(), extraSecret, data, req.getInstanceId());
    }

    @Override
    public void scale(KubernetesClient client, MiddlewareScaleRequestDTO req) {
        boolean enableMetrics = Boolean.TRUE.equals(req.getMetricsEnabled());
        // IK 修改 Elasticsearch 的 Pod 模板，即使副本数和资源都没变，也要提交主资源。
        boolean installIk = Boolean.TRUE.equals(req.getIk()) && "elasticsearch".equals(adapter.code());
        boolean hasScale = hasScaleFields(req) || installIk;

        boolean found = false;
        for (CustomResourceDefinitionContext crd : adapter.contexts()) {
            GenericKubernetesResource live = client.genericKubernetesResources(crd)
                    .inNamespace(req.getNamespace())
                    .withName(req.getName())
                    .get();
            if (live == null) {
                continue;
            }
            found = true;
            boolean changed = false;
            if (hasScale) {
                // 在实时对象上覆盖规格，保留平台未建模的字段。
                adapter.applyScale(live, crd, req);
                changed = true;
            }
            // 旧模板可能缺少主容器，此时不能把无变化的对象当成 IK 安装成功。
            if (installIk && !Boolean.TRUE.equals(adapter.ikInstalled(live))) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "Elasticsearch 模板不完整，无法安装 IK");
            }
            if (enableMetrics) {
                // 只补采集相关字段（exporter/metricsConfig），不碰规格 —— 避免空值把资源字段冲掉
                changed |= adapter.ensureMetrics(live, crd, req);
            }
            if (!changed) {
                continue;
            }
            // GET 返回的 managedFields 不能带回 SSA。
            stripApplyMetadata(live);
            // 与仓内其它 CR 更新一致：SSA + forceConflicts（fetch-overlay 已保留未建模字段）
            client.genericKubernetesResources(crd)
                    .inNamespace(req.getNamespace())
                    .resource(live)
                    .fieldManager(ServerSideApply.FIELD_MANAGER)
                    .forceConflicts()
                    .serverSideApply();
        }
        if (!found) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_NOT_EXIST);
        }
        // 附属组件（目前只有 ES 的 Kibana）：会增删 CR，不能混进上面按上下文 SSA 的循环
        if (req.getKibana() != null) {
            adapter.applyAccessory(client, req);
        }
        if (enableMetrics) {
            // 编辑时按原方式补齐采集资源，已存在的对象允许替换。
            ensureMetricsResources(client, req);
        }
    }

    /** 请求里有没有真正的规格改动（只有 metricsEnabled 时不能走 applyScale —— 空资源字段会冲掉原值）。 */
    private static boolean hasScaleFields(MiddlewareScaleRequestDTO req) {
        return req.getReplicas() != null
                || notBlank(req.getCpuRequest()) || notBlank(req.getCpuLimit())
                || notBlank(req.getMemoryRequest()) || notBlank(req.getMemoryLimit());
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    @Override
    public void delete(KubernetesClient client, MiddlewareDeleteRequestDTO req) {
        // 每个主资源都必须已接受删除或已不存在。拒绝和结果未知时禁止回收卷、凭据及附属资源。
        for (CustomResourceDefinitionContext crd : adapter.contexts()) {
            deletePrimary(client, crd, req);
        }
        // 用非短路合并保留每次清理尝试，某个附属对象失败不应跳过后续对象。
        boolean complete = true;
        for (CustomResourceDefinitionContext crd : adapter.accessoryContexts()) {
            complete &= deleteQuietly(client, crd, req.getNamespace(), req.getName());
        }
        // 采集资源始终跟随实例，保留数据卷时必须同时保留凭据。
        complete &= deleteMetricsResources(client, req.getNamespace(), req.getName());
        if (!req.isKeepPvc()) {
            // PVC 删除失败仍按原逻辑立即上抛，不能先行删除数据对应的凭据。
            client.persistentVolumeClaims().inNamespace(req.getNamespace())
                    .withLabel(adapter.pvcSelector(req.getName(), req.getInstanceId()))
                    .delete();
            complete &= deleteCredentials(client, req);
        }
        requireCleanupComplete(complete);
    }

    /** 回收平台密码、外部存储和实例鉴权凭据。不同凭据可能独立存在，逐一核对清理结果。 */
    private boolean deleteCredentials(KubernetesClient client, MiddlewareDeleteRequestDTO req) {
        boolean complete = true;
        if (adapter.usesPlatformPassword()) {
            complete = deleteSecretQuietly(client, req.getNamespace(), secretName(req));
        }
        String extraSecret = adapter.extraSecretName(req.getName());
        if (extraSecret != null) {
            complete &= deleteSecretQuietly(client, req.getNamespace(), extraSecret);
        }
        String authSecret = adapter.authSecretName(req.getName());
        if (authSecret != null) {
            complete &= deleteSecretQuietly(client, req.getNamespace(), authSecret);
        }
        return complete;
    }

    /** 同一实例可能涉及多个主资源，重试时允许已完成的那部分返回 404。 */
    private static void deletePrimary(KubernetesClient client, CustomResourceDefinitionContext crd,
                                      MiddlewareDeleteRequestDTO req) {
        try {
            client.genericKubernetesResources(crd).inNamespace(req.getNamespace()).withName(req.getName()).delete();
        } catch (KubernetesClientException failure) {
            if (failure.getCode() != 404) {
                throw failure;
            }
        }
    }

    @Override
    public MiddlewareInstanceLiveDTO detail(KubernetesClient client, MiddlewareDetailRequestDTO req) {
        MiddlewareInstanceLiveDTO out = new MiddlewareInstanceLiveDTO();
        List<String> warnings = new ArrayList<>();
        out.setWarnings(warnings);
        // Redis 哨兵、Kafka 等可能有多个实例 CR。主对象的读取错误仍交给调用方处理。
        GenericKubernetesResource live = null;
        List<MiddlewareInstanceLiveDTO.CrView> related = new ArrayList<>();
        for (CustomResourceDefinitionContext crd : adapter.contexts()) {
            GenericKubernetesResource found = client.genericKubernetesResources(crd)
                    .inNamespace(req.getNamespace()).withName(req.getName()).get();
            if (found == null) {
                continue;
            }
            if (live == null) {
                live = found;
            } else {
                related.add(toCrView(found));
            }
        }
        List<String> unreadable = new ArrayList<>();
        for (CustomResourceDefinitionContext crd : adapter.accessoryContexts()) {
            // 附属对象读取失败保留告警和类型，主对象与其余区块照常显示。
            readAccessory(client, req, crd, related, unreadable, warnings);
        }
        out.setUnreadableRelatedKinds(unreadable);
        out.setRelatedCrs(related);
        // 详情页的条件和插件信息均来自首个存在的主 CR。
        out.setConditions(conditionsOf(live));
        if (live != null) {
            out.setKind(live.getKind());
            out.setApiVersion(live.getApiVersion());
            if (live.getMetadata() != null) {
                out.setName(live.getMetadata().getName());
                out.setCreatedAt(live.getMetadata().getCreationTimestamp());
            }
            out.setYaml(Serialization.asYaml(live));
            // 可选插件（IK）以 CR 为准回显；适配器不适用时保持 null，前端退回台账
            out.setIkInstalled(adapter.ikInstalled(live));
        }

        // Pod 和卷可以使用不同标签。只有实际读取卷时才进入 PVC 区块的降级处理。
        String selector = adapter.statusSelector(req.getName(),
                live == null ? null : live.getKind(), req.getInstanceId());
        // 单独生成卷选择器，避免用 Pod 标签查询不到实例的数据卷。
        String pvcSelector = adapter.pvcSelector(req.getName(), req.getInstanceId());
        // 将 PVC 查询延迟到详情组装阶段执行，卷读取失败时可以单独降级。
        return MiddlewareInstanceDetails.read(client, req, out, selector,
                () -> client.persistentVolumeClaims().inNamespace(req.getNamespace())
                        .withLabelSelector(pvcSelector).list().getItems(), null);
    }

    private static void readAccessory(KubernetesClient client, MiddlewareDetailRequestDTO req,
                                      CustomResourceDefinitionContext crd,
                                      List<MiddlewareInstanceLiveDTO.CrView> related,
                                      List<String> unreadable, List<String> warnings) {
        try {
            GenericKubernetesResource found = client.genericKubernetesResources(crd)
                    .inNamespace(req.getNamespace()).withName(req.getName()).get();
            if (found != null) {
                related.add(toCrView(found));
            }
        } catch (RuntimeException e) {
            unreadable.add(crd.getKind());
            if (e instanceof KubernetesClientException kce && kce.getCode() == 403) {
                warnings.add("无权查看 " + crd.getKind() + "，无法确认是否已部署。请联系管理员检查 RBAC 模板中 "
                        + crd.getGroup() + "/" + crd.getPlural() + " 的 get 权限。");
            } else {
                warnings.add(crd.getKind() + " 读取失败，无法确认是否已部署。请稍后刷新重试。");
                // 客户端解析错误可能包含资源原文和请求路径。
                log.warn("读取附属资源 {} 失败，异常类型 {}", crd.getKind(), e.getClass().getSimpleName());
            }
        }
    }

    @Override
    public List<MiddlewareStatusResultDTO> status(KubernetesClient client, MiddlewareStatusRequestDTO req) {
        List<MiddlewareStatusResultDTO> out = new ArrayList<>();
        for (String name : req.getNames()) {
            // 多种 CR 共用一个实例名时，按适配器声明顺序选取首个存在的主对象。
            GenericKubernetesResource live = firstResource(client, req, name);
            MiddlewareStatusResultDTO dto = new MiddlewareStatusResultDTO();
            dto.setName(name);
            if (live == null) {
                dto.setStatus("FAILED");
                dto.setMessage("实例对象不存在（可能已被删除）");
                out.add(dto);
                continue;
            }
            // 按主资源种类和对应的实例标识选择 Pod，供实际副本数与就绪数统计使用。
            List<Pod> pods = client.pods().inNamespace(req.getNamespace())
                    // ⚠️ 必须用 withLabelSelector（整串 selector）；withLabel 单参是「按 key 存在」
                    .withLabelSelector(adapter.statusSelector(name, live.getKind(), instanceIdOf(req, name)))
                    .list().getItems();
            long ready = pods.stream().filter(MiddlewareResources::podReady).count();
            dto.setReplicas(pods.size());
            dto.setReadyReplicas((int) ready);
            // 版本：台账里没记的那几款（Redis/MySQL/PG/RabbitMQ）只能从线上推，见 MiddlewareAdapter#deployedVersion
            dto.setVersion(adapter.deployedVersion(live, pods));
            // 判定同时看 Pod 数与 CR 信号：只看「现存 Pod 是否全就绪」会把
            // 「3 个 broker 只起来 2 个」判成 READY（真集群验证踩过）
            // 先问适配器「数据层面有没有问题」：ES 的 health=red 只有它能说出是哪个索引、
            // 为什么（一次 ES 调用）。它答不上来时，下面的通用规则仍然兜底成「健康状况 red」。
            // ⚠️ 只在有 Pod 时才问：Pod 都没有时 ES 必然连不上，白等一个超时。
            String failure = pods.isEmpty()
                    ? null : adapter.dataProblem(client, req.getNamespace(), name, live);
            if (failure == null) {
                // 产品数据面没有给出原因时检查 CR 的健康状态和条件。
                failure = crFailureMessage(live);
            }
            if (failure == null) {
                // Milvus 的条件是 StorageReady/EtcdReady/...，共享规则匹配不到
                failure = adapter.crProblem(live);
            }
            // 对照期望数量、就绪数与初始化信号，区分启动中、降级与失败。
            MiddlewareStatusEvaluator.Result verdict = MiddlewareStatusEvaluator.evaluate(pods.size(), ready,
                    adapter.desiredPods(live, live.getKind()),
                    crInitializing(live), failure);
            dto.setStatus(verdict.status());
            dto.setMessage(verdict.message());
            // 附属组件（如 Kibana）出问题 → 降级，不谎报运行中
            String accessory = adapter.accessoryProblem(client, req.getNamespace(), name);
            if (accessory != null && !"FAILED".equals(verdict.status())) {
                dto.setStatus("DEGRADED");
                dto.setMessage(verdict.message() + "；" + accessory);
            }
            out.add(dto);
        }
        return out;
    }

    private GenericKubernetesResource firstResource(KubernetesClient client, MiddlewareStatusRequestDTO req,
                                                    String name) {
        for (CustomResourceDefinitionContext crd : adapter.contexts()) {
            GenericKubernetesResource found = client.genericKubernetesResources(crd)
                    .inNamespace(req.getNamespace()).withName(name).get();
            if (found != null) {
                return found;
            }
        }
        return null;
    }

    /** 从 CR 的 status 里读硬失败：ECK 的 health=red、以及各类 Operator 的 Ready/Available=False condition。 */
    private static String crFailureMessage(GenericKubernetesResource res) {
        Object status = res.getAdditionalProperties().get("status");
        if (!(status instanceof Map<?, ?> st)) {
            return null;
        }
        if ("red".equals(st.get("health"))) {
            return "Operator 报告健康状况为 red";
        }
        if (!(st.get("conditions") instanceof List<?> conditions)) {
            return null;
        }
        for (Object c : conditions) {
            if (!(c instanceof Map<?, ?> cm)) {
                continue;
            }
            boolean bad = "False".equals(cm.get("status"))
                    && ("Ready".equals(cm.get("type")) || "Available".equals(cm.get("type")));
            if (!bad) {
                continue;
            }
            Object msg = cm.get("message");
            String text = msg == null ? "" : String.valueOf(msg).trim();
            // 空消息的 Ready=False 可能出现在初始化阶段，继续查找下一条有原因的失败条件。
            if (!text.isEmpty()) {
                return text;
            }
        }
        return null;
    }

    /** CR 是否处在初始化阶段（Operator 在 bootstrap / 滚动中）。 */
    private static boolean crInitializing(GenericKubernetesResource res) {
        Object status = res.getAdditionalProperties().get("status");
        if (!(status instanceof Map<?, ?> st) || !(st.get("conditions") instanceof List<?> conditions)) {
            return false;
        }
        for (Object c : conditions) {
            if (c instanceof Map<?, ?> cm
                    && "Initializing".equals(cm.get("type"))
                    && "True".equals(cm.get("status"))) {
                return true;
            }
        }
        return false;
    }

    private static String instanceIdOf(MiddlewareStatusRequestDTO req, String name) {
        return req.getInstanceIds() == null ? null : req.getInstanceIds().get(name);
    }

    /**
     * 业务指标的采集资源由 Service 和 ServiceMonitor 组成，名称由 MetricsResources 生成。
     *
     * <p><b>best-effort</b>：建失败只记日志、不阻断建实例 —— 监控问题不该挡住一个刚建好的数据库；
     * 详情页业务指标没数据就是它的表现。核心 CR 的失败仍走原来的回滚。
     */
    private void createMetricsResources(KubernetesClient client, MiddlewareCreateRequestDTO req,
                                        List<MiddlewareAdapter.CrSpec> created) {
        if (!Boolean.TRUE.equals(req.getMetricsEnabled())) {
            return;   // 业务指标默认不采
        }
        MiddlewareAdapter.MetricsSpec spec;
        try {
            // 创建时以首个成功提交的 CR 类型决定指标规格，未创建时传空。
            String kind = created.isEmpty() ? null : created.get(0).resource().getKind();
            spec = adapter.metricsSpec(req.getName(), kind, req.getInstanceId());
        } catch (RuntimeException e) {
            log.warn("中间件指标规格生成失败，异常类型 {}", e.getClass().getSimpleName());
            return;
        }
        if (spec == null) {
            return;
        }
        List<MiddlewareAdapter.CrSpec> made = new ArrayList<>();
        try {
            // 产品可以定制采集资源，按返回顺序下发并记录成功项。
            for (MiddlewareAdapter.CrSpec s : adapter.buildMetricsResources(req, spec)) {
                client.genericKubernetesResources(s.context())
                        .inNamespace(req.getNamespace()).resource(s.resource())
                        .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
                made.add(s);
            }
            created.addAll(made);
        } catch (RuntimeException e) {
            // 半套比没有更糟（Service 在、ServiceMonitor 没有）：已建的一并撤掉
            made.forEach(s -> deleteQuietly(client, s.context(), req.getNamespace(),
                    s.resource().getMetadata().getName()));
            log.warn("中间件采集资源创建失败，业务指标将不可用，异常类型 {}", e.getClass().getSimpleName());
        }
    }

    /** 编辑时补开业务指标：建（或补齐）Service + ServiceMonitor，幂等。 */
    private void ensureMetricsResources(KubernetesClient client, MiddlewareScaleRequestDTO req) {
        // 编辑时沿用旧规则，不从存量 CR 推断类型。
        MiddlewareAdapter.MetricsSpec spec = adapter.metricsSpec(req.getName(), null, req.getInstanceId());
        if (spec == null) {
            return;
        }
        MiddlewareCreateRequestDTO create = new MiddlewareCreateRequestDTO();
        create.setName(req.getName());
        create.setNamespace(req.getNamespace());
        create.setInstanceId(req.getInstanceId());
        // 编辑时采用 createOrReplace 补齐已存在的资源，沿用原有的降级处理。
        try {
            for (MiddlewareAdapter.CrSpec s : MetricsResources.build(create, spec)) {
                client.genericKubernetesResources(s.context())
                        .inNamespace(create.getNamespace()).resource(s.resource()).createOrReplace();
            }
        } catch (RuntimeException e) {
            log.warn("中间件采集资源更新失败，业务指标将不可用，异常类型 {}", e.getClass().getSimpleName());
        }
    }
}
