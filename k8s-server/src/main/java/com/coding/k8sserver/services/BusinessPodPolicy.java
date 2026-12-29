package com.coding.k8sserver.services;

import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.models.app.AppExecutionContext;
import com.coding.k8sserver.kube.ManifestApplier;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.EnvFromSource;
import io.fabric8.kubernetes.api.model.EnvVar;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import io.fabric8.kubernetes.api.model.LocalObjectReference;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.Service;
import io.fabric8.kubernetes.api.model.ServicePort;
import io.fabric8.kubernetes.api.model.ServiceSpec;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeProjection;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static com.coding.k8sserver.services.BusinessCredentials.Use.*;
import static com.coding.k8sserver.services.BusinessCredentials.deny;

/** 只在普通工作负载、应用和初始化任务入口执行，不改变组件和流水线的 SA。 */
public final class BusinessPodPolicy {
    private static final KubernetesSerialization K8S = new KubernetesSerialization();
    private BusinessPodPolicy() {}

    private static void checkAccount(String name) {
        if (name != null && !name.isEmpty() && !"default".equals(name)) {
            throw deny("普通业务只允许使用 default ServiceAccount，请先核对原有专用账号的用途");
        }
    }

    /**
     * 检查业务 Pod 是否符合平台限制。
     *
     * @param namespace 资源所属的命名空间
     * @param client 访问目标集群的客户端
     */
    public static void enforce(PodSpec spec, String namespace, KubernetesClient client, BusinessCredentials.Scope scope) {
        if (spec == null) {
            throw deny("缺少 Pod 模板");
        }
        checkAccount(spec.getServiceAccountName());
        checkAccount(spec.getServiceAccount());
        spec.setAutomountServiceAccountToken(false);
        for (LocalObjectReference ref : spec.getImagePullSecrets()) {
            scope.require(client, namespace, ref.getName(), PULL, "imagePullSecrets");
        }
        containers(spec.getContainers(), "containers", namespace, client, scope);
        containers(spec.getInitContainers(), "initContainers", namespace, client, scope);
        for (Volume volume : spec.getVolumes()) {
            String field = "volumes[" + volume.getName() + "]";
            if (volume.getCsi() != null && volume.getCsi().getNodePublishSecretRef() != null) {
                throw deny(field + " 普通业务不能向 CSI 驱动传递凭据，请使用已配置的 PVC");
            }
            if (volume.getHostPath() != null) {
                // 应用与独立工作负载的宿主机目录权限不同，按已核验的执行上下文区分。
                checkHostPath(volume.getName(), scope);
            }
            if (volume.getNfs() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "nfs");
            }
            if (volume.getCsi() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "csi");
            }
            if (volume.getSecret() != null) {
                scope.require(client, namespace, volume.getSecret().getSecretName(), FILE, field + ".secret");
            }
            if (volume.getProjected() != null) {
                for (VolumeProjection source : volume.getProjected().getSources()) {
                    if (source.getServiceAccountToken() != null) {
                        throw deny(field + " 普通业务不能投射 ServiceAccount 令牌");
                    }
                    if (source.getSecret() != null) {
                        scope.require(client, namespace, source.getSecret().getName(), FILE, field + ".projected.secret");
                    }
                }
            }
        }
    }

    private static void checkHostPath(String name, BusinessCredentials.Scope scope) {
        if (scope.applicationScope()) {
            // 仅应用允许平台管理员切入租户后继续使用宿主机目录。
            BusinessResourcePolicy.checkAppHostPath(name, scope.adminInTenantView());
        } else {
            BusinessResourcePolicy.checkVolume(name, "hostPath");
        }
    }

    private static void containers(List<Container> containers, String field, String namespace,
                                   KubernetesClient client, BusinessCredentials.Scope scope) {
        if (containers == null) {
            return;
        }
        for (Container container : containers) {
            String path = field + "[" + container.getName() + "]";
            for (EnvVar env : container.getEnv()) {
                if (env.getValueFrom() != null && env.getValueFrom().getSecretKeyRef() != null) {
                    scope.require(client, namespace, env.getValueFrom().getSecretKeyRef().getName(), ENV,
                            path + ".env[" + env.getName() + "]", env.getValueFrom().getSecretKeyRef().getKey());
                }
            }
            for (EnvFromSource from : container.getEnvFrom()) {
                if (from.getSecretRef() != null) {
                    scope.require(client, namespace, from.getSecretRef().getName(), ENV, path + ".envFrom");
                }
            }
        }
    }

    /** 复核清单并关闭 Pod 的服务账号令牌自动挂载，保留未建模字段及原有文档顺序。 */
    public static String manifest(String yaml, AppExecutionContext app, KubernetesClient client,
                                  BusinessCredentials credentials) {
        return manifest(yaml, app, client, credentials, false);
    }

    /**
     * 检查清单中的业务工作负载及其 Pod 配置。
     *
     * @param client 访问目标集群的客户端
     */
    public static String manifest(String yaml, AppExecutionContext app, KubernetesClient client,
                                  BusinessCredentials credentials, boolean preview) {
        List<GenericKubernetesResource> objects = ManifestApplier.parse(yaml);
        boolean changed = false;
        BusinessCredentials.Scope scope = credentials.scope(app.clusterId(), app);
        if (preview) {
            scope.preview();
        }
        for (GenericKubernetesResource obj : objects) {
            if ("Secret".equals(obj.getKind())) {
                throw deny("请通过 Secret 管理创建凭据，应用清单只能引用已有凭据");
            }
            if ("Service".equals(obj.getKind())) {
                Service svc = K8S.convertValue(obj, Service.class);
                ServiceSpec spec = svc.getSpec();
                if (spec != null) {
                    BusinessResourcePolicy.checkExposure(spec.getType(), spec.getExternalIPs());
                    if ("NodePort".equals(spec.getType())) {
                        for (ServicePort p : spec.getPorts()) {
                            if (p.getNodePort() == null) {
                                throw deny("缺少平台分配的 NodePort，请重新保存服务配置");
                            }
                            int port = p.getNodePort();
                            if (port < BusinessResourcePolicy.NODE_PORT_MIN || port > BusinessResourcePolicy.NODE_PORT_MAX) {
                                String name = svc.getMetadata().getName();
                                // 端口超出当前范围时，查询同名 Service，确认本应用是否已经在使用该端口。
                                Service live = client.services().inNamespace(app.namespace()).withName(name).get();
                                boolean retained = live != null && live.getMetadata().getLabels() != null
                                        && app.appId().equals(live.getMetadata().getLabels().get("platform.coding/app"))
                                        && live.getSpec() != null && "NodePort".equals(live.getSpec().getType())
                                        && live.getSpec().getPorts().stream().anyMatch(old -> p.getNodePort().equals(old.getNodePort()));
                                BusinessResourcePolicy.checkNodePort(port, retained);
                            }
                        }
                    }
                }
            }
            if (!"Deployment".equals(obj.getKind()) && !"StatefulSet".equals(obj.getKind())) {
                continue;
            }
            Map<String, Object> raw = obj.get("spec", "template", "spec");
            if (raw == null) {
                throw deny("应用缺少 Pod 模板");
            }
            if (!app.namespace().equals(obj.getMetadata().getNamespace())) {
                throw deny("应用目标命名空间不匹配");
            }
            // 将模板转为 PodSpec 校验业务限制，只有令牌自动挂载设置会写回原始清单。
            enforce(K8S.convertValue(raw, PodSpec.class), app.namespace(), client, scope);
            if (!Boolean.FALSE.equals(raw.get("automountServiceAccountToken"))) {
                raw.put("automountServiceAccountToken", false);
                changed = true;
            }
        }
        // 仅在修改过模板时重新输出 YAML，无须改动时保留原文。
        return changed ? objects.stream().map(K8S::asYaml)
                .map(doc -> doc.replaceFirst("^---\\s*", "")).collect(Collectors.joining("\n---\n")) : yaml;
    }
}
