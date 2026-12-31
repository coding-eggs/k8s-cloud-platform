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
     * 校验业务 Pod 的服务账号、凭据引用和挂载限制，并关闭服务账号令牌自动挂载。
     *
     * @param spec 待检查的 Pod 规格，校验过程中会关闭服务账号令牌自动挂载
     * @param namespace 资源所属的命名空间
     * @param client 访问目标集群的客户端
     * @param scope 本次操作共享的凭据引用及受限资源权限校验上下文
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
                // 应用和独立工作负载使用相同的挂载权限，按当前操作者核对。
                BusinessResourcePolicy.checkVolume(volume.getName(), "hostPath", scope::canManageRestrictedResources);
            }
            if (volume.getNfs() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "nfs", scope::canManageRestrictedResources);
            }
            if (volume.getCsi() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "csi", scope::canManageRestrictedResources);
            }
            if (volume.getSecret() != null) {
                scope.require(client, namespace, volume.getSecret().getSecretName(), FILE, field + ".secret");
            }
            // 投射卷逐项拒绝令牌并检查其 Secret，与普通卷共用本次校验范围。
            checkProjectedSources(volume, field, namespace, client, scope);
        }
    }

    /** 按投射来源的声明顺序校验，发现不允许的来源立即终止。 */
    private static void checkProjectedSources(Volume volume, String field, String namespace, KubernetesClient client,
                                              BusinessCredentials.Scope scope) {
        if (volume.getProjected() == null) {
            return;
        }
        for (VolumeProjection source : volume.getProjected().getSources()) {
            if (source.getServiceAccountToken() != null) {
                throw deny(field + " 普通业务不能投射 ServiceAccount 令牌");
            }
            if (source.getSecret() != null) {
                scope.require(client, namespace, source.getSecret().getName(), FILE, field + ".projected.secret");
            }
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
     * @param yaml 按发布顺序排列的资源清单
     * @param app 本次发布的应用及目标命名空间
     * @param client 访问目标集群的客户端
     * @param credentials 本次清单的凭据和受限资源校验入口
     * @param preview 是否按预览规则核对应用依赖凭据
     * @return 改写令牌挂载设置后的清单，无须改写时返回原文
     */
    public static String manifest(String yaml, AppExecutionContext app, KubernetesClient client,
                                  BusinessCredentials credentials, boolean preview) {
        List<GenericKubernetesResource> objects = ManifestApplier.parse(yaml);
        boolean changed = false;
        // 同一份清单内共享凭据和管理员资格检查，正式发布时重新建立校验范围。
        BusinessCredentials.Scope scope = credentials.scope(app.clusterId(), app);
        if (preview) {
            scope.preview();
        }
        for (GenericKubernetesResource obj : objects) {
            if ("Secret".equals(obj.getKind())) {
                throw deny("请通过 Secret 管理创建凭据，应用清单只能引用已有凭据");
            }
            if ("Service".equals(obj.getKind())) {
                // 转成 Service 核对暴露权限和历史端口，保留清单中的原始对象。
                validateService(K8S.convertValue(obj, Service.class), app, client, scope);
                continue;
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

    /** 先检查服务暴露权限，再逐个核对平台分配的 NodePort。 */
    private static void validateService(Service service, AppExecutionContext app, KubernetesClient client,
                                        BusinessCredentials.Scope scope) {
        ServiceSpec spec = service.getSpec();
        if (spec == null) {
            return;
        }
        // 非 NodePort 服务也可能使用外部地址，必须先执行统一权限校验。
        BusinessResourcePolicy.checkExposure(spec.getType(), spec.getExternalIPs(), scope::canManageRestrictedResources);
        if (!"NodePort".equals(spec.getType())) {
            return;
        }
        for (ServicePort entry : spec.getPorts()) {
            Integer port = entry.getNodePort();
            if (port == null) {
                throw deny("缺少平台分配的 NodePort，请重新保存服务配置");
            }
            if (port >= BusinessResourcePolicy.NODE_PORT_MIN && port <= BusinessResourcePolicy.NODE_PORT_MAX) {
                continue;
            }
            // 仅对范围外的端口查询同名服务。本应用仍在使用的历史端口可以保留。
            String name = service.getMetadata().getName();
            Service live = client.services().inNamespace(app.namespace()).withName(name).get();
            boolean retained = live != null && live.getMetadata().getLabels() != null
                    && app.appId().equals(live.getMetadata().getLabels().get("platform.coding/app"))
                    && live.getSpec() != null && "NodePort".equals(live.getSpec().getType())
                    && live.getSpec().getPorts().stream().anyMatch(old -> port.equals(old.getNodePort()));
            BusinessResourcePolicy.checkNodePort(port, retained);
        }
    }
}
