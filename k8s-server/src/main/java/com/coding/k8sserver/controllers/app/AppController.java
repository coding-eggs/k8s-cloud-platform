package com.coding.k8sserver.controllers.app;

import com.coding.common.models.app.AppApplyRequestDTO;
import com.coding.common.models.app.AppDependencySecretRequestDTO;
import com.coding.common.models.app.AppEventDTO;
import com.coding.common.models.app.AppEventsRequestDTO;
import com.coding.common.models.app.AppInitRequestDTO;
import com.coding.common.models.app.AppInitResultDTO;
import com.coding.common.models.app.AppObjectRefDTO;
import com.coding.common.models.app.AppPruneRequestDTO;
import com.coding.common.models.app.AppRenderRequestDTO;
import com.coding.common.models.app.AppRenderResultDTO;
import com.coding.common.models.app.AppStatusRequestDTO;
import com.coding.common.models.app.AppStatusResultDTO;
import com.coding.common.models.app.NodePortUseDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.common.models.k8s.dto.IngressListenerSetRequestDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import com.coding.k8sserver.app.AppApplyService;
import com.coding.k8sserver.app.AppDependencySecretService;
import com.coding.k8sserver.app.AppEventsService;
import com.coding.k8sserver.app.AppIngressService;
import com.coding.k8sserver.app.AppInitService;
import com.coding.k8sserver.app.AppRenderService;
import com.coding.k8sserver.app.AppStatusService;
import com.coding.k8sserver.app.AppTargetGuard;
import com.coding.k8sserver.components.AccessBoundary;
import com.coding.k8sserver.components.AccessBoundaryAware;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 应用编排的集群侧入口（**UPSTREAM 边界**）：只由 platform-api 调用，归属校验与权限在那一侧。
 */
@Tag(name = "应用编排", description = "渲染 / 落盘 / 清理 / 状态")
@RestController
@RequestMapping("/application")
public class AppController implements AccessBoundaryAware {

    private final AppTargetGuard targets;
    private final AppRenderService render;
    private final AppApplyService apply;
    private final AppStatusService status;
    private final AppInitService init;
    private final AppIngressService ingress;
    private final AppDependencySecretService dependencySecrets;
    private final AppEventsService events;

    public AppController(AppTargetGuard targets, AppRenderService render, AppApplyService apply, AppStatusService status,
                         AppInitService init, AppIngressService ingress,
                         AppDependencySecretService dependencySecrets, AppEventsService events) {
        this.targets = targets;
        this.render = render;
        this.apply = apply;
        this.status = status;
        this.init = init;
        this.ingress = ingress;
        this.dependencySecrets = dependencySecrets;
        this.events = events;
    }

    @Override
    public AccessBoundary accessBoundary() {
        return AccessBoundary.UPSTREAM;
    }

    @PostMapping("/render")
    @Operation(summary = "逐节点渲染并合并成一份清单（不写集群）")
    public ResponseData<AppRenderResultDTO> render(@RequestBody AppRenderRequestDTO request) {
        KubernetesClient client =
                targets.require(request.getContext(), request.getClusterId(), request.getNamespace(), request.getAppId());
        AppRenderResultDTO result = render.render(request);
        if (request.isPreview() && result.getProblems().stream().noneMatch(p -> "ERROR".equals(p.getSeverity()))) {
            apply.preview(request, client, result.getManifest());
        }
        return new ResponseData<>(result);
    }

    @PostMapping("/apply")
    @Operation(summary = "把合并后的清单 SSA 到集群（fieldManager=platform-app）")
    public ResponseData<List<AppObjectRefDTO>> apply(@RequestBody AppApplyRequestDTO request) {
        return new ResponseData<>(apply.apply(request));
    }

    @PostMapping("/prune")
    @Operation(summary = "删除差集对象（PVC 默认跳过）")
    public ResponseData<Integer> prune(@RequestBody AppPruneRequestDTO request) {
        return new ResponseData<>(apply.prune(request));
    }

    @PostMapping("/init")
    @Operation(summary = "跑一次中间件初始化（一次性 Job，等完成并取日志）")
    public ResponseData<AppInitResultDTO> init(@RequestBody AppInitRequestDTO request) {
        targets.require(request.getContext(), request.getClusterId(), request.getNamespace(),
                request.getContext() == null ? null : request.getContext().appId());
        return new ResponseData<>(init.run(request));
    }

    @PostMapping("/dependency-secrets")
    @Operation(summary = "把跨命名空间依赖的凭据 Secret 对齐到应用命名空间",
            description = "幂等 SSA；副本带平台标签，本应用不再需要的副本会被删掉。发布 / 初始化前由 platform-api 调用")
    public ResponseData<Void> dependencySecrets(@RequestBody AppDependencySecretRequestDTO request) {
        targets.require(request.getContext(), request.getClusterId(), request.getNamespace(), request.getAppId());
        dependencySecrets.sync(request);
        return new ResponseData<>();
    }

    @PostMapping("/status")
    @Operation(summary = "现读这些对象的就绪状态")
    public ResponseData<AppStatusResultDTO> status(@RequestBody AppStatusRequestDTO request) {
        targets.client(request.getContext(), request.getClusterId());
        targets.validateRefs(request.getContext(), request.getObjects());
        return new ResponseData<>(status.status(request));
    }

    @PostMapping("/events")
    @Operation(summary = "应用自己的 Kubernetes 事件（排障第一现场）",
            description = "按平台标签 platform.coding/app 找对象，工作负载建出来的 ReplicaSet/Pod 按名字前缀并入；"
                    + "按 lastTimestamp 倒序，最多 limit 条（默认 200）")
    public ResponseData<List<AppEventDTO>> events(@RequestBody AppEventsRequestDTO request) {
        targets.require(request.getContext(), request.getClusterId(), request.getNamespace(), request.getAppId());
        return new ResponseData<>(events.events(request));
    }

    @PostMapping("/ingress-listenerset")
    @Operation(summary = "下发/删除命名空间的应用端口池 ListenerSet",
            description = "幂等 SSA；listeners 为空 = 删除并去掉命名空间放行标签；ListenerSet CRD 缺失返回 false")
    public ResponseData<Boolean> ingressListenerSet(@RequestBody IngressListenerSetRequestDTO request) {
        return new ResponseData<>(ingress.apply(request));
    }

    @GetMapping("/ingress-listenerset")
    @Operation(summary = "查询命名空间应用端口池 ListenerSet 状态")
    public ResponseData<IngressListenerSetStatusDTO> ingressListenerSetStatus(@RequestParam String clusterId,
                                                                             @RequestParam String namespace,
                                                                             @RequestParam String name) {
        return new ResponseData<>(ingress.status(clusterId, namespace, name));
    }

    @GetMapping("/service-ports")
    @Operation(summary = "查询 Service 声明的端口（应用端口池只分配网关 Service 上已声明的端口）")
    public ResponseData<List<Integer>> servicePorts(@RequestParam String clusterId,
                                                              @RequestParam String namespace,
                                                              @RequestParam String name) {
        return new ResponseData<>(ingress.servicePorts(clusterId, namespace, name));
    }

    @GetMapping("/node-ports")
    @Operation(summary = "查询集群里所有 Service 已占用的 nodePort（平台给 NodePort 暴露挑端口时避让）")
    public ResponseData<List<NodePortUseDTO>> usedNodePorts(
            @RequestParam String clusterId) {
        return new ResponseData<>(ingress.usedNodePorts(clusterId));
    }
}
