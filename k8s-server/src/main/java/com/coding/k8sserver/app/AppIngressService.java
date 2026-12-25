package com.coding.k8sserver.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.app.AppGatewayHttps;
import com.coding.common.models.app.NodePortUseDTO;
import com.coding.common.models.k8s.dto.IngressListenerDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetRequestDTO;
import com.coding.common.models.k8s.dto.IngressListenerSetStatusDTO;
import com.coding.k8sserver.components.ExternalGatewayObjects;
import com.coding.k8sserver.components.IngressListenerSetObjects;
import com.coding.k8sserver.components.IstioGatewayCertificate;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.ServerSideApply;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.NamespaceBuilder;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.client.KubernetesClient;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 应用端口池的集群侧（零业务）：命名空间 ListenerSet、命名空间放行标签、网关 Service 声明的端口。
 *
 * <p>挂在应用编排入口（UPSTREAM 边界）而不是组件入口：调用方是租户的保存 / 发布，平台组件端点要求平台侧身份，
 * 租户 token 会被 403。归属校验在 platform-api（应用属于该租户、命名空间是应用自己的）。
 */
@org.springframework.stereotype.Service
public class AppIngressService {

    /** 命名空间放行标签专用的 field manager：只拥有这几个键，给空 Map 就是全部摘掉 */
    static final String INGRESS_LABEL_FIELD_MANAGER = "platform-ingress-label";

    private final KubernetesClientFactory clients;

    public AppIngressService(KubernetesClientFactory clients) {
        this.clients = clients;
    }

    /** listeners 非空：先打放行标签，再 SSA ListenerSet；为空：删 ListenerSet、摘标签。CRD 或父 Gateway 缺失返回 false */
    public boolean apply(IngressListenerSetRequestDTO request) {
        IngressListenerSetObjects.validate(request);
        KubernetesClient client = clients.getAdminClient(request.getClusterId());
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName(IngressListenerSetObjects.CRD_NAME).get() == null) {
            return false;
        }
        boolean empty = request.getListeners() == null || request.getListeners().isEmpty();
        if (empty) {
            client.genericKubernetesResources(IngressListenerSetObjects.CRD)
                    .inNamespace(request.getNamespace()).withName(request.getName()).delete();
            if (IngressListenerSetObjects.isPlatformIngress(request)) {
                AppGatewayGrant.revoke(client, request.getNamespace());
            }
            applyNamespaceLabels(client, request.getNamespace(), Map.of());
            return true;
        }
        // 父 Gateway 不存在时 SSA 也会成功，但 ListenerSet 永远不会被接受、路由挂不上：当作「不支持」返回
        GenericKubernetesResource gateway = client.genericKubernetesResources(ExternalGatewayObjects.CRD)
                .inNamespace(request.getParentNamespace()).withName(request.getParentName()).get();
        if (gateway == null) {
            return false;
        }
        String ns = request.getNamespace();
        boolean https = request.getListeners().stream().anyMatch(l -> "HTTPS".equals(l.getProtocol()));
        AppGatewayHttps.Settings settings =
                https ? ExternalGatewayObjects.applicationHttps(gateway) : AppGatewayHttps.DEFAULTS;
        if (https) {
            checkChangedTlsReferences(client, request, settings);
        }
        Map<String, String> labels = request.getNamespaceLabels() == null ? Map.of() : request.getNamespaceLabels();
        Namespace namespace = applyNamespaceLabels(client, ns, labels);
        AppGatewayGrant.Change change = https ? AppGatewayGrant.ensure(client, ns, namespace, settings) : null;
        try {
            client.genericKubernetesResources(IngressListenerSetObjects.CRD)
                    .inNamespace(ns).resource(IngressListenerSetObjects.build(request, settings))
                    .fieldManager(ServerSideApply.FIELD_MANAGER).forceConflicts().serverSideApply();
        } catch (RuntimeException e) {
            if (change != null) {
                try {
                    change.rollback(client);
                } catch (RuntimeException cleanup) {
                    e.addSuppressed(cleanup);
                }
            }
            throw e;
        }
        if (!https && IngressListenerSetObjects.isPlatformIngress(request)) {
            AppGatewayGrant.revoke(client, ns);
        }
        return true;
    }

    /** 共享证书只检查一次。既有引用不变时，证书异常不应阻塞其他服务发布或回收。 */
    private static void checkChangedTlsReferences(KubernetesClient client, IngressListenerSetRequestDTO request,
                                                  AppGatewayHttps.Settings settings) {
        GenericKubernetesResource existing = client.genericKubernetesResources(IngressListenerSetObjects.CRD)
                .inNamespace(request.getNamespace()).withName(request.getName()).get();
        HashMap<String, IngressListenerSetStatusDTO.Listener> previous =
                new HashMap<String, IngressListenerSetStatusDTO.Listener>();
        IngressListenerSetObjects.status(existing, settings).getListeners().forEach(l -> previous.put(l.getName(), l));
        for (IngressListenerDTO listener : request.getListeners()) {
            if (!"HTTPS".equals(listener.getProtocol())) {
                continue;
            }
            IngressListenerSetStatusDTO.Listener old = previous.get(listener.getName());
            if (old != null && listener.getPort().equals(old.getPort())
                    && settings.secretName().equals(old.getTlsSecret())) {
                continue;
            }
            IstioGatewayCertificate.verify(client, settings);
            return;
        }
    }

    /** 每个 listener 是否生效 / 冲突；CRD 或对象不存在时 exists=false */
    public IngressListenerSetStatusDTO status(String clusterId, String namespace, String name) {
        KubernetesClient client = clients.getAdminClient(clusterId);
        if (client.apiextensions().v1().customResourceDefinitions()
                .withName(IngressListenerSetObjects.CRD_NAME).get() == null) {
            return new IngressListenerSetStatusDTO();
        }
        GenericKubernetesResource resource = client.genericKubernetesResources(IngressListenerSetObjects.CRD)
                .inNamespace(namespace).withName(name).get();
        IngressListenerSetStatusDTO status = IngressListenerSetObjects.status(resource);
        if (status.getListeners().stream().noneMatch(l -> "HTTPS".equals(l.getProtocol()))) {
            return status;
        }
        GenericKubernetesResource gateway = client.genericKubernetesResources(ExternalGatewayObjects.CRD)
                .inNamespace(AppGatewayHttps.SECRET_NAMESPACE).withName("external-gateway").get();
        return gateway == null ? new IngressListenerSetStatusDTO()
                : IngressListenerSetObjects.status(resource, ExternalGatewayObjects.applicationHttps(gateway));
    }

    /** Service 声明的端口；Service 不存在返回空 */
    public List<Integer> servicePorts(String clusterId, String namespace, String name) {
        Service svc = clients.getAdminClient(clusterId).services().inNamespace(namespace).withName(name).get();
        if (svc == null || svc.getSpec() == null || svc.getSpec().getPorts() == null) {
            return List.of();
        }
        return svc.getSpec().getPorts().stream().map(ServicePort::getPort).filter(Objects::nonNull).toList();
    }

    /** 集群里所有 Service 已占用的 nodePort（全部命名空间、每个端口一条）；给平台挑 NodePort 时避让用 */
    public List<NodePortUseDTO> usedNodePorts(String clusterId) {
        List<NodePortUseDTO> out = new ArrayList<>();
        for (Service svc : clients.getAdminClient(clusterId).services().inAnyNamespace().list().getItems()) {
            if (svc.getSpec() == null) {
                continue;
            }
            recordPort(out, svc, svc.getSpec().getHealthCheckNodePort());
            if (svc.getSpec().getPorts() != null) {
                for (ServicePort p : svc.getSpec().getPorts()) {
                    recordPort(out, svc, p.getNodePort());
                }
            }
        }
        return out;
    }

    private static void recordPort(List<NodePortUseDTO> out, Service svc, Integer port) {
        if (port == null || port <= 0) {
            return;
        }
        NodePortUseDTO row = new NodePortUseDTO();
        row.setNamespace(svc.getMetadata().getNamespace());
        row.setName(svc.getMetadata().getName());
        row.setNodePort(port);
        out.add(row);
    }

    private static Namespace applyNamespaceLabels(KubernetesClient client, String namespace, Map<String, String> labels) {
        Namespace ns = new NamespaceBuilder()
                .withNewMetadata().withName(namespace).withLabels(new LinkedHashMap<>(labels)).endMetadata()
                .build();
        return client.namespaces().resource(ns).fieldManager(INGRESS_LABEL_FIELD_MANAGER).forceConflicts().serverSideApply();
    }
}
