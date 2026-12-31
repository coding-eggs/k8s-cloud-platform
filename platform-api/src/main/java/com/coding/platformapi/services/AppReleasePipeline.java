package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.app.AppNodeDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppSpecDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.data.mapper.system.PlatformAppReleaseMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppExecution;
import com.coding.data.models.system.PlatformAppRelease;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformIngressPort;
import com.coding.platformapi.app.AppCanary;
import com.coding.platformapi.app.AppEnvResolver;
import com.coding.platformapi.app.AppEnvResolver.AppEnvRow;
import com.coding.platformapi.app.AppEnvResolver.ServiceAddr;
import com.coding.platformapi.app.AppObjectNames;
import com.coding.platformapi.app.AppScheduling;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppServiceInjection;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.app.AppSnapshot;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 执行器的两个接缝：发布前校验（PRECHECK）与渲染请求构造（RENDER）。
 *
 * <p>引用在这里（RENDER 时）才解析：快照里存的是 {@code ${依赖.字段}} 原文，
 * 连接信息每次都从中间件现取，不会把地址或凭据位置固化进发布记录。
 */
@Slf4j
@Component
public class AppReleasePipeline implements AppReleasePrecheck, AppReleaseRenderer {

    private static final Set<String> NODE_EXCLUDED = Set.of("imageRepo", "imageTag", "env", "configFiles", "otel", "mesh",
            "affinity", "volumes", "volumeMounts", "buildSource", AppCanary.KEY,
            "gatewayTlsSecret", "gatewayHostname", "gatewayPathPrefix");

    private final PlatformApplicationMapper apps;
    private final PlatformAppReleaseMapper releases;
    private final AppDependencyService dependencies;
    private final PlatformAppServiceMapper services;
    private final IngressPortService ports;
    private final IngressListenerSync listeners;
    private final AppControlPlaneGuard controlPlane;
    private final AppVolumeGuard volumes;
    private final NodePortAllocator nodePorts;

    public AppReleasePipeline(PlatformApplicationMapper apps, PlatformAppReleaseMapper releases,
                              AppDependencyService dependencies, PlatformAppServiceMapper services,
                              IngressPortService ports, IngressListenerSync listeners, AppControlPlaneGuard controlPlane,
                              AppVolumeGuard volumes, NodePortAllocator nodePorts) {
        this.volumes = volumes;
        this.nodePorts = nodePorts;
        this.controlPlane = controlPlane;
        this.apps = apps;
        this.releases = releases;
        this.dependencies = dependencies;
        this.services = services;
        this.ports = ports;
        this.listeners = listeners;
    }

    /** 核对应用发布与流水线配置的约束。 */
    @Override
    public void check(PlatformAppExecution execution) {
        PlatformApplication app = apps.selectById(execution.getAppId());
        PlatformAppRelease release = releases.selectByNo(execution.getAppId(), execution.getReleaseNo());
        if (app == null || release == null) {
            throw error("发布或应用不存在");
        }
        AppSnapshot snapshot = AppSnapshot.parse(release.getSnapshotJson());
        // 只看被引用的依赖：没人用的依赖还在创建中，不该挡住别的服务发布
        List<String> notReady = dependencies.notReady(referencedDependencies(snapshot));
        if (!notReady.isEmpty()) {
            throw error(String.join("；", notReady));
        }
        // 后台阶段已经恢复提交人的身份，按当前授权复核本次实际变更。
        List<String> problems = problems(app, snapshot);
        if (!problems.isEmpty()) {
            throw error(String.join("；", problems));
        }
        // 在下发任何路由之前：端口到位、ListenerSet 同步好（缺 CRD / 没开端口池在这里就拦下）
        reconcileIngress(app, snapshot);
    }

    /**
     * 网关端口与 ListenerSet 对账（spec §5.3 / §6）：
     * <ul>
     *   <li>快照里网关方式的服务：确保有端口（下线后重新上线、回滚到旧版本时端口已释放 → 重新分配），协议以快照为准；</li>
     *   <li>快照里有网关方式的服务时，整份同步命名空间的 ListenerSet；</li>
     *   <li>改离网关方式的端口<b>不在这里放</b>，见 {@link #afterRelease}。</li>
     * </ul>
     */
    private void reconcileIngress(PlatformApplication app, AppSnapshot snapshot) {
        Map<String, String> wanted = new LinkedHashMap<>();
        snapshot.publishing().forEach((key, desired) -> {
            String protocol = AppServiceDesired.gatewayProtocol(desired);
            if (protocol != null) {
                wanted.put(key, protocol);
            }
        });
        if (!wanted.isEmpty()) {
            IngressPortService.PortRange pool = ports.currentPool(app.getClusterId());
            if (pool == null) {
                throw error("集群未启用应用端口池（Istio 组件编辑里配置），不能用网关方式暴露："
                        + String.join("、", wanted.keySet()));
            }
            // 先独立预留端口，再按本次发布（含回滚）的快照更新监听。校验失败时保留原监听配置。
            String cluster = app.getClusterId();
            String ns = app.getNamespace();
            listeners.syncAllocating(cluster, ns,
                    () -> wanted.forEach((key, protocol) -> ports.lock(cluster, ns, app.getId(), key, protocol, pool)),
                    () -> wanted.forEach((key, protocol) -> ports.allocate(cluster, ns, app.getId(), key, protocol, pool)));
        }
    }

    /**
     * 发布成功后：本应用持有、但快照<b>和</b>期望配置都不再是网关方式的端口，摘掉 listener 并释放（M6）。
     * 放在发布前会让「发布失败、线上仍是旧版本」时旧路由先失去 listener。失败只记日志、端口保留，下次成功发布再放。
     */
    @Override
    public void afterRelease(PlatformAppExecution execution) {
        PlatformApplication app = apps.selectById(execution.getAppId());
        PlatformAppRelease release = releases.selectByNo(execution.getAppId(), execution.getReleaseNo());
        if (app == null || release == null) {
            return;
        }
        AppSnapshot snapshot = AppSnapshot.parse(release.getSnapshotJson());
        Set<String> keep = new HashSet<>();
        snapshot.services().forEach((key, desired) -> {
            if (AppServiceDesired.gatewayProtocol(desired) != null) {
                keep.add(key);
            }
        });
        // 除发布快照使用的端口外，尚未发布且未标记删除的网关配置也要保留端口。
        for (PlatformAppService row : services.selectByApp(app.getId())) {
            // 从未待删除的服务草稿中识别仍需网关的服务，避免提前释放其端口。
            if (!Boolean.TRUE.equals(row.getPendingDelete())
                    && AppServiceDesired.gatewayProtocol(AppSnapshot.parseMap(row.getDesiredJson())) != null) {
                keep.add(row.getServiceKey());
            }
        }
        Set<String> leaving = new LinkedHashSet<>();
        List<PlatformIngressPort> held = ports.activeOfApp(app.getId());
        for (PlatformIngressPort p : held == null ? List.<PlatformIngressPort>of() : held) {
            if (!keep.contains(p.getServiceKey())) {
                leaving.add(p.getServiceKey());
            }
        }
        if (leaving.isEmpty()) {
            return;
        }
        try {
            listeners.syncReleasing(app.getClusterId(), app.getNamespace(),
                    p -> app.getId().equals(p.getAppId()) && leaving.contains(p.getServiceKey()),
                    () -> leaving.forEach(key -> ports.release(app.getId(), key)));
        } catch (RuntimeException e) {
            log.warn("应用 {} 发布后释放网关端口失败（端口保留，下次成功发布再放）",
                    app.getId(), FailureDiagnostics.diagnostic(e));
        }
    }

    /** 下线完成后：摘掉本应用的 listener 并释放全部网关端口；同步失败只记日志、端口保留 */
    @Override
    public void afterOffline(PlatformAppExecution execution) {
        PlatformApplication app = apps.selectById(execution.getAppId());
        if (app == null) {
            return;
        }
        try {
            listeners.syncReleasing(app.getClusterId(), app.getNamespace(),
                    p -> app.getId().equals(p.getAppId()), () -> ports.releaseApp(app.getId()));
        } catch (RuntimeException e) {
            // 端口保留（listener 还在集群上）：再上线直接复用，删应用时释放
            log.warn("应用 {} 下线后同步 ListenerSet 失败，网关端口保留", app.getId(), FailureDiagnostics.diagnostic(e));
        }
    }

    /** 构造应用发布使用的流水线。 */
    @Override
    public AppRenderRequestDTO build(PlatformApplication app, PlatformAppRelease release) {
        // 用该发布号对应的快照重新构建渲染请求，不读取当前服务草稿替换发布内容。
        return buildRequest(app, release.getReleaseNo(), AppSnapshot.parse(release.getSnapshotJson()));
    }

    /** 组装触发发布流水线所需的请求。 */
    public AppRenderRequestDTO buildRequest(PlatformApplication app, int releaseNo, AppSnapshot snapshot) {
        return buildRequest(app, releaseNo, snapshot, false);
    }

    /**
     * 按发布快照组装正式发布或预览所需的渲染请求。
     *
     * @param app 待渲染的应用及其部署位置
     * @param releaseNo 本次渲染使用的应用发布号
     * @param snapshot 本次发布的应用配置、服务及保留节点快照
     * @param preview 是否用于发布预览。预览时尚未分配网关端口的路由可用占位监听器名称展示差异
     */
    public AppRenderRequestDTO buildRequest(PlatformApplication app, int releaseNo, AppSnapshot snapshot,
                                            boolean preview) {
        if (snapshot.services().isEmpty()) {
            throw error("发布不含任何服务");
        }
        Context ctx = context(app, snapshot);
        List<AppNodeDTO> nodes = new ArrayList<>();
        Map<String, List<AppInjectDTO>> inject = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : snapshot.publishing().entrySet()) {
            String key = e.getKey();
            Map<String, Object> desired = e.getValue();
            // 提取该服务的灰度配置，决定是否额外创建灰度节点并配置分流。
            AppCanary.Spec canary = AppCanary.of(desired);
            // 稳定版沿用服务键，应用级注入参数取合并后的生效配置。
            AppNodeDTO stable = node(app, key, key, desired, snapshot.effective(key), ctx, inject, problems);
            // 网关路由挂在稳定版节点，是否接收外部灰度流量由服务的灰度设置决定。
            applyGatewayRoute(app, key, desired, stable, canary, preview);
            if (canary != null && AppSettings.isL7(snapshot.app())) {
                // 内部灰度：挂在 stable Service 上的网格路由，经 waypoint 的集群内调用按同一权重分流（设计 §4.2）。
                // 只在灰度中 + 线上应用设置为 L7 时给：没灰度的服务清单不变
                Map<String, Object> mesh = new LinkedHashMap<>();
                mesh.put("kind", AppServiceDesired.serviceProtocol(desired).toLowerCase(Locale.ROOT));
                // 集群内的七层分流也使用灰度后端的权重和请求头条件。
                mesh.put("canary", canaryBackend(app, key, canary));
                stable.getParams().put("meshRoute", mesh);
            }
            nodes.add(stable);
            if (canary != null) {
                // 灰度节点使用独立名称，由稳定版上的网关或网格路由分流，自身不单独暴露。
                String canaryKey = AppCanary.nodeKey(key);
                // 灰度节点使用独立配置合并应用设置，仍按原服务键解析引用。
                AppNodeDTO c = node(app, key, canaryKey, canary.desired(),
                        AppSettings.effective(canary.desired(), snapshot.app()), ctx, inject, problems);
                c.getParams().put("replicas", canary.replicas());
                c.getParams().put("autoscalingEnabled", false);
                c.getParams().put("expose", "none");
                c.getParams().remove("nodePort");
                c.getParams().remove("route");
                nodes.add(c);
            }
        }
        if (!problems.isEmpty()) {
            throw error(String.join("；", problems));
        }
        AppSpecDTO spec = new AppSpecDTO();
        spec.setNamespace(app.getNamespace());
        spec.setSettings(Map.of());
        spec.setNodes(nodes);
        spec.setEdges(List.of());

        AppRenderRequestDTO req = new AppRenderRequestDTO();
        req.setClusterId(app.getClusterId());
        req.setContext(AppExecutionContext.from(app));
        req.setNamespace(app.getNamespace());
        req.setAppId(app.getId());
        req.setAppSlug(app.getSlug());
        req.setRevision(releaseNo);
        req.setPreview(preview);
        if (!snapshot.retained().isEmpty()) {
            PlatformAppRelease online = releases.selectByNo(app.getId(), app.getLiveReleaseNo());
            if (online == null || online.getManifest() == null || online.getManifest().isBlank()) {
                throw error("无法读取线上版本清单，请刷新后重新发布");
            }
            req.setRetainedNodes(snapshot.retainedNodes());
            req.setPreviousManifest(online.getManifest());
        }
        req.setSpec(spec);
        req.setInjectByNode(inject);
        return req;
    }

    /** 使用网关时撤销直接暴露的端口，按本次预览或发布选择监听器。 */
    private void applyGatewayRoute(PlatformApplication app, String key, Map<String, Object> desired,
                                   AppNodeDTO stable, AppCanary.Spec canary, boolean preview) {
        String gateway = AppServiceDesired.gatewayProtocol(desired);
        if (gateway == null) {
            return;
        }
        // 网关方式：Service 保持 ClusterIP，路由挂到命名空间 ListenerSet 上分到的那个 listener
        Map<String, Object> params = stable.getParams();
        params.put("expose", "none");
        params.remove("nodePort");
        Map<String, Object> route = new LinkedHashMap<>();
        // HTTPS 由 Istio 终止 TLS，路由到原有 HTTP 服务。证书只在 ListenerSet 引用。
        route.put("kind", "TCP".equals(gateway) ? "tcp" : "http");
        if ("HTTPS".equals(gateway) && desired.get("gatewayPathPrefix") != null) {
            route.put("pathPrefix", desired.get("gatewayPathPrefix"));
        }
        route.put("parentName", IngressListenerSync.LISTENER_SET);
        // 依据服务端口分配确定路由绑定的监听名称，预览场景单独处理。
        route.put("sectionName", sectionName(app, key, gateway, preview));
        if (canary != null && canary.external()) {
            // 仅开启外部灰度时为网关配置灰度后端。
            route.put("canary", canaryBackend(app, key, canary));
        }
        params.put("route", route);
    }

    /**
     * 一个渲染节点。{@code serviceKey} 用于报错前缀和配置文件解析，{@code nodeKey} 决定对象名
     * （canary 节点 = {@code <key>-canary}）。
     */
    private AppNodeDTO node(PlatformApplication app, String serviceKey, String nodeKey, Map<String, Object> desired,
                            Map<String, Object> effective, Context ctx, Map<String, List<AppInjectDTO>> inject,
                            List<String> problems) {
        // 与预检使用相同的快照校验，稳定版和灰度版分别生成自己的隐藏变量。
        AppEnvResolver.Result environment = resolveEnvironment(desired, ctx);
        environment.problems().forEach(problem -> problems.add(serviceKey + "：" + problem.getMessage()));
        inject.put(nodeKey, environment.env());
        // 文件只能使用地址字段，发现问题时由外层汇总并阻止整批下发。
        List<Map<String, Object>> files = resolveFiles(serviceKey, desired, ctx, problems);

        Map<String, Object> params = new LinkedHashMap<>();
        desired.forEach((k, v) -> {
            if (!NODE_EXCLUDED.contains(k)) {
                params.put(k, v);
            }
        });
        params.put("image", AppServiceDesired.image(desired));
        // 调度与挂载：desired 存的是工作负载页的紧凑形状，这里翻成 K8s 原生字段给 chart（affinity / 卷 / 挂载点）
        Map<String, Object> affinity = AppScheduling.k8sAffinity(scheduling(desired, "affinity"));
        if (affinity != null) {
            params.put("podAffinity", affinity);
        }
        // 从调度配置转换 Pod 卷定义，空列表不写入渲染参数。
        List<Map<String, Object>> volumes = AppScheduling.k8sVolumes(schedulingList(desired, "volumes"));
        if (!volumes.isEmpty()) {
            params.put("podVolumes", volumes);
        }
        // 挂载位置单独转换为容器挂载参数，与 Pod 卷定义分开传递。
        List<Map<String, Object>> mounts = AppScheduling.k8sVolumeMounts(schedulingList(desired, "volumeMounts"));
        if (!mounts.isEmpty()) {
            params.put("podVolumeMounts", mounts);
        }
        if (AppServiceDesired.port(desired) != null && "TCP".equals(AppServiceDesired.serviceProtocol(desired))) {
            params.put("protocol", "tcp");   // Service 端口名用 tcp（Istio 按端口名判协议）；HTTP 不带此键，参数不变
        }
        // otel / mesh 翻译成通用注入参数（k8s-server 只透传）；没有这两块时什么都不加
        // 链路追踪 / 网格是应用级设置：先合并进该服务的生效配置
        params.putAll(AppServiceInjection.params(effective, AppObjectNames.objectName(app.getSlug(), nodeKey)));
        if (!files.isEmpty()) {
            params.put("configFiles", files);   // 引用已替换成值；没有配置文件就不带这个键（参数不变 = 不滚动）
        }
        // 拉取权限不在这里补：imagePullSecrets 只取自快照（用户意图，回滚才能逐字还原）。
        // 平台 Harbor 的拉取凭据靠命名空间 default SA 上挂着的 platform-registry-pull —— 它在分配命名空间时
        // 下发，也可由「重下发全部模板」补；chart 不设 serviceAccountName，Pod 走 default SA，由 SA 准入带上。
        AppNodeDTO node = new AppNodeDTO();
        node.setKey(nodeKey);
        node.setKind(AppServiceDesired.kindOf(desired));   // 原样发给 k8s-server
        node.setParams(params);
        return node;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> scheduling(Map<String, Object> desired, String key) {
        return desired.get(key) instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> schedulingList(Map<String, Object> desired, String key) {
        return desired.get(key) instanceof List<?> list ? (List<Map<String, Object>>) list : List.of();
    }

    /** stable 路由上的 canary 后端：{@code {service, weight, header: {name, value} | null}} */    private static Map<String, Object> canaryBackend(PlatformApplication app, String key, AppCanary.Spec canary) {
        Map<String, Object> out = new LinkedHashMap<>();
        // 路由后端名按灰度节点键生成，与渲染出的灰度 Service 名称一致。
        out.put("service", AppObjectNames.objectName(app.getSlug(), AppCanary.nodeKey(key)));
        out.put("weight", canary.weight());
        out.put("header", canary.header() == null ? null
                : Map.of("name", canary.header().name(), "value", canary.header().value()));
        return out;
    }

    private String sectionName(PlatformApplication app, String key, String protocol, boolean preview) {
        Integer port = ports.portOf(app.getId(), key);
        if (port != null) {
            return IngressListenerSync.sectionName(port, protocol);
        }
        if (preview) {
            return "p-unallocated";
        }
        throw error("服务 " + key + " 的网关端口尚未分配（发布前校验会分配，请重试发布）");
    }

    /** 预览只展示问题列表，正式提交保留校验抛出的业务码。 */
    public List<String> problems(PlatformApplication app, AppSnapshot snapshot) {
        try {
            checkConstraints(app, snapshot);
        } catch (CloudPlatformException denied) {
            return List.of(denied.getMessage());
        }
        List<String> out = new ArrayList<>(referenceProblems(app, snapshot));
        out.addAll(nodePortClashes(snapshot));
        return out;
    }

    private void checkConstraints(PlatformApplication app, AppSnapshot snapshot) {
        // 只把本次参与发布的服务交给控制面调度限制检查。
        controlPlane.assertAllowed(snapshot.publishing());
        for (Map<String, Object> desired : snapshot.publishing().values()) {
            volumes.assertAllowed(desired);
            AppCanary.Spec canary = AppCanary.of(desired);
            if (canary != null) {
                // 灰度节点有独立的卷配置，也需要通过卷使用限制检查。
                volumes.assertAllowed(canary.desired());
            }
        }
        // 基于完整快照检查本次发布的 NodePort 使用情况。
        nodePorts.checkRelease(app, snapshot);
    }

    /** 发布、回滚、晋级和灰度均复核最终快照。引用错误可一次返回多条。 */
    List<String> validate(PlatformApplication app, AppSnapshot snapshot) {
        checkConstraints(app, snapshot);
        List<String> clashes = nodePortClashes(snapshot);
        if (!clashes.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.NODE_PORT_CONFLICT, String.join("；", clashes));
        }
        return referenceProblems(app, snapshot);
    }

    /** 快照里所有引用能否解析，每条问题带服务名。 */
    private List<String> referenceProblems(PlatformApplication app, AppSnapshot snapshot) {
        Context ctx;
        try {
            // 一个快照共用同一份连接和服务地址，读不到连接时沿用原有的单条错误。
            ctx = context(app, snapshot);
        } catch (CloudPlatformException e) {
            return List.of(e.getMessage());
        }
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : snapshot.publishing().entrySet()) {
            // 先检查稳定版，再检查灰度版，错误列表仍按服务和版本顺序返回。
            AppCanary.Spec canary = AppCanary.of(e.getValue());
            List<Map<String, Object>> versions = canary == null ? List.of(e.getValue())
                    : List.of(e.getValue(), canary.desired());
            for (Map<String, Object> desired : versions) {
                // 预检只拦截错误，不将提示升级为发布失败。
                AppEnvResolver.Result environment = resolveEnvironment(desired, ctx);
                environment.problems().stream().filter(problem -> "ERROR".equals(problem.getSeverity()))
                        .forEach(problem -> out.add(e.getKey() + "：" + problem.getMessage()));
                // 环境变量有错时仍收集同版本的文件问题。
                resolveFiles(e.getKey(), desired, ctx, out);
            }
        }
        return out;
    }

    /** 历史快照直接参与预检和渲染，不能将损坏的变量列表或行当作空配置。 */
    private static AppEnvResolver.Result resolveEnvironment(Map<String, Object> desired, Context context) {
        Object raw = desired.get("env");
        if (raw != null && !(raw instanceof List<?>)) {
            return new AppEnvResolver.Result(List.of(), List.of(AppProblemDTO.error(null, "环境变量必须是列表")));
        }
        // 引用分析会跳过无法读取的行，发布前必须先拒绝这些行，避免静默丢失配置。
        if (raw instanceof List<?> entries && entries.stream().anyMatch(item -> !(item instanceof Map<?, ?>))) {
            return new AppEnvResolver.Result(List.of(), List.of(AppProblemDTO.error(null, "环境变量行格式错误")));
        }
        // 沿用保存时对标识字段的处理，变量值保留原文。
        List<AppEnvRow> rows = AppServiceDesired.envRows(desired);
        // 只使用当前应用已解析的依赖和有端口的服务。
        return AppEnvResolver.resolve(rows, context.connections(), context.addrs());
    }

    /** 同一应用里两个服务填了同一个固定 NodePort：集群只会给第一个，第二个 apply 时才报错，在这里提前拦下 */
    static List<String> nodePortClashes(AppSnapshot snapshot) {
        Map<Integer, String> owner = new LinkedHashMap<>();
        List<String> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> e : snapshot.services().entrySet()) {
            Integer np = AppServiceDesired.nodePort(e.getValue());
            if (np == null) {
                continue;
            }
            String first = owner.putIfAbsent(np, e.getKey());
            if (first != null) {
                out.add(e.getKey() + "：NodePort 端口 " + np + " 已被服务 " + first + " 使用");
            }
        }
        return out;
    }

    /**
     * 配置文件内容里的引用替换成值（只认 host/port/address/url；保存时已拦过凭据，这里再拦一次，
     * 防止手工改过的快照把凭据位置展开进 ConfigMap）。问题追加进 problems，带服务名。
     */
    private static List<Map<String, Object>> resolveFiles(String key, Map<String, Object> desired, Context ctx,
                                                          List<String> problems) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, String> f : AppServiceDesired.configFiles(desired)) {
            AppEnvResolver.TextResult t = AppEnvResolver.resolveText(f.get("path"), f.get("content"),
                    ctx.connections, ctx.addrs);
            t.problems().forEach(p -> problems.add(key + "：" + p.getMessage()));
            if (t.value() != null) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("path", f.get("path"));
                m.put("content", t.value());
                out.add(m);
            }
        }
        return out;
    }

    /**
     * 发布流水线所用的连接和地址信息。
     *
     * @param connections 连接信息
     * @param addrs 服务地址
     */
    private record Context(Map<String, ConnInfo> connections, Map<String, ServiceAddr> addrs) {
    }

    private Context context(PlatformApplication app, AppSnapshot snapshot) {
        // 只解析快照实际引用的连接，并带上租户、应用和命名空间限定查询范围。
        Map<String, ConnInfo> conns = dependencies.connectionsOf(referencedDependencies(snapshot),
                app.getTenantId(), app.getId(), app.getNamespace());
        // 仅为声明服务端口的节点生成可供其他服务引用的地址。
        Map<String, ServiceAddr> addrs = snapshot.services().entrySet().stream()
                .filter(e -> AppServiceDesired.port(e.getValue()) != null)
                .collect(Collectors.toMap(Map.Entry::getKey,
                        e -> new ServiceAddr(AppObjectNames.objectName(app.getSlug(), e.getKey()),
                                AppServiceDesired.port(e.getValue()))));
        return new Context(conns, addrs);
    }

    /** 快照内服务的环境变量与配置文件引用到的依赖（就绪检查与连接信息都只针对它们）。 */
    static List<PlatformAppDependency> referencedDependencies(AppSnapshot snapshot) {
        Set<String> refs = new HashSet<>();
        snapshot.publishing().values().forEach(d -> {
            refs.addAll(AppServiceDesired.references(d));
            AppCanary.Spec canary = AppCanary.of(d);
            if (canary != null) {
                refs.addAll(AppServiceDesired.references(canary.desired()));
            }
        });
        return snapshot.dependencies().stream().filter(d -> refs.contains(d.getDepKey())).toList();
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
