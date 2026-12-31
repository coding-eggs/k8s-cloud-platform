package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ManagedTlsCertificate.Usage;
import io.fabric8.kubernetes.api.model.Container;
import io.fabric8.kubernetes.api.model.HasMetadata;
import io.fabric8.kubernetes.api.model.ObjectMeta;
import io.fabric8.kubernetes.api.model.PodSpec;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.SecretProjection;
import io.fabric8.kubernetes.api.model.Volume;
import io.fabric8.kubernetes.api.model.VolumeMount;
import io.fabric8.kubernetes.api.model.VolumeProjection;
import io.fabric8.kubernetes.api.model.batch.v1.JobTemplateSpec;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.AppsAPIGroupDSL;
import io.fabric8.kubernetes.client.dsl.V1BatchAPIGroupDSL;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Stream;

/** 只读调用方可见的 Pod 模板和独立 Pod，每种工作负载只查一次，不读取 Secret 内容。 */
@Service
public class CertificateUsageService {
    private static final String APP = "platform.coding/app";
    private static final String NODE = "platform.coding/app-node";

    /**
     * 查找引用指定证书的资源。
     *
     * @param client 访问目标集群的客户端
     * @param namespace 资源所属的命名空间
     * @param secretNames 待查找引用的证书 Secret 名称集合，为空时返回空列表
     */
    public List<Usage> find(KubernetesClient client, String namespace, Set<String> secretNames) {
        CertificateRules.namespace(namespace);
        if (secretNames == null || secretNames.isEmpty()) {
            return List.of();
        }
        secretNames.forEach(CertificateRules::name);
        Scan scan = new Scan(namespace, Set.copyOf(secretNames), new LinkedHashSet<>());
        AppsAPIGroupDSL apps = client.apps();
        // 逐类扫描控制器模板，任一类缺少列举权限时报告查询不完整，避免误判为没有引用。
        scan.templates("deployments.apps", () -> apps.deployments().inNamespace(namespace).list().getItems(),
                d -> d.getSpec() == null ? null : d.getSpec().getTemplate());
        scan.templates("statefulsets.apps", () -> apps.statefulSets().inNamespace(namespace).list().getItems(),
                s -> s.getSpec() == null ? null : s.getSpec().getTemplate());
        scan.templates("daemonsets.apps", () -> apps.daemonSets().inNamespace(namespace).list().getItems(),
                d -> d.getSpec() == null ? null : d.getSpec().getTemplate());
        // 跳过由 Deployment 管理的 ReplicaSet，独立副本集仍需检查模板。
        scan.templates("replicasets.apps", () -> apps.replicaSets().inNamespace(namespace).list().getItems(),
                r -> r.getSpec() == null ? null : r.getSpec().getTemplate());
        V1BatchAPIGroupDSL batch = client.batch().v1();
        // 仅在此处统计独立 Job，CronJob 生成的任务由其上层模板统一覆盖。
        scan.templates("jobs.batch", () -> batch.jobs().inNamespace(namespace).list().getItems(),
                j -> j.getSpec() == null ? null : j.getSpec().getTemplate());
        // 从 CronJob 的 Job 模板中继续提取 Pod 模板，尚未生成任务时也能发现引用。
        scan.templates("cronjobs.batch", () -> batch.cronjobs().inNamespace(namespace).list().getItems(), c -> {
            JobTemplateSpec job = c.getSpec() == null ? null : c.getSpec().getJobTemplate();
            return job == null || job.getSpec() == null ? null : job.getSpec().getTemplate();
        });
        // 将独立 Pod 包装成模板参与同一检查，排除已有控制器管理的 Pod。
        scan.templates("pods", () -> client.pods().inNamespace(namespace).list().getItems(),
                p -> new PodTemplateSpec(p.getMetadata(), p.getSpec()));
        return List.copyOf(scan.rows());
    }

    /**
     * 汇集目标空间中的凭据及其使用记录。
     *
     * @param namespace 命名空间名称
     * @param secrets 扫描涉及的 Secret 名称集合
     * @param rows 证书使用情况记录
     */
    private record Scan(String namespace, Set<String> secrets, Set<Usage> rows) {
        <T extends HasMetadata> void templates(String resource, Supplier<List<T>> list,
                                              Function<T, PodTemplateSpec> template) {
            List<T> items;
            try {
                items = list.get();
            } catch (KubernetesClientException e) {
                if (e.getCode() != 403) {
                    throw e;
                }
                throw new CloudPlatformException(EnumResponseType.K8S_RBAC_FORBIDDEN,
                        "无法完整查询证书挂载，缺少命名空间 " + namespace + " 的 " + resource + " list 权限");
            }
            for (T workload : items) {
                ObjectMeta meta = workload.getMetadata();
                if (meta == null || !namespace.equals(meta.getNamespace()) || meta.getName() == null
                        || meta.getDeletionTimestamp() != null || generated(workload)) {
                    continue;
                }
                PodTemplateSpec pod = template.apply(workload);
                if (pod == null || pod.getSpec() == null) {
                    continue;
                }
                ObjectMeta podMeta = pod.getMetadata();
                if (podMeta != null && podMeta.getNamespace() != null && !namespace.equals(podMeta.getNamespace())) {
                    continue;
                }
                mounts(workload, pod);
            }
        }

        private void mounts(HasMetadata workload, PodTemplateSpec pod) {
            PodSpec spec = pod.getSpec();
            Map<String,Volume> volumes = new HashMap<>();
            for (Volume volume : spec.getVolumes()) {
                if (volume.getSecret() != null || volume.getProjected() != null) {
                    volumes.put(volume.getName(), volume);
                }
            }
            if (volumes.isEmpty()) {
                return;
            }

            // chart 的 app 是应用 ID，app-node 是服务节点 key。不能从名称或第三方 Helm 标签推断归属。
            Map<String, String> labels = labels(workload.getMetadata());
            if (!labels.containsKey(APP)) {
                labels = labels(pod.getMetadata());
            }
            String app = labels.get(APP);
            String node = app == null ? null : labels.get(NODE);
            for (Container container : Stream.concat(spec.getContainers().stream(), spec.getInitContainers().stream()).toList()) {
                for (VolumeMount mount : container.getVolumeMounts()) {
                    // 只登记实际挂载的引用，按 subPath 收窄同一投射卷中的证书来源。
                    collectMount(workload, container, mount, volumes.get(mount.getName()), app, node);
                }
            }
        }

        /** 只返回请求范围内的证书，保留工作负载、容器和挂载路径的对应关系。 */
        private void collectMount(HasMetadata workload, Container container, VolumeMount mount, Volume volume,
                                  String app, String node) {
            if (volume == null || mount.getMountPath() == null) {
                return;
            }
            for (String secret : mountedSecrets(volume, mount.getSubPath())) {
                if (!secrets.contains(secret)) {
                    continue;
                }
                rows.add(new Usage(secret, workload.getKind(), workload.getMetadata().getName(), app, node,
                        container.getName(), mount.getMountPath(),
                        mount.getSubPath() != null && !mount.getSubPath().isBlank()
                                || mount.getSubPathExpr() != null && !mount.getSubPathExpr().isBlank()));
            }
        }
    }

    private static Map<String,String> labels(ObjectMeta meta) {
        return meta == null || meta.getLabels() == null ? Map.of() : meta.getLabels();
    }

    private static List<String> mountedSecrets(Volume volume, String subPath) {
        ArrayList<String> result = new ArrayList<String>();
        if (volume.getSecret() != null && volume.getSecret().getSecretName() != null) {
            result.add(volume.getSecret().getSecretName());
        }
        if (volume.getProjected() == null) {
            return result;
        }
        for (VolumeProjection projection : volume.getProjected().getSources()) {
            SecretProjection secret = projection.getSecret();
            if (secret == null || secret.getName() == null) {
                continue;
            }
            if (subPath != null && !subPath.isBlank() && !secret.getItems().isEmpty()
                    && secret.getItems().stream().noneMatch(item -> subPath.equals(item.getPath())
                        || item.getPath().startsWith(subPath + "/"))) {
                continue;
            }
            result.add(secret.getName());
        }
        return result;
    }

    private static boolean generated(HasMetadata item) {
        return item.getMetadata().getOwnerReferences().stream().anyMatch(owner ->
                Boolean.TRUE.equals(owner.getController()) && switch (item.getKind()) {
                    case "Pod" -> true;
                    case "ReplicaSet" -> "Deployment".equals(owner.getKind());
                    case "Job" -> "CronJob".equals(owner.getKind());
                    default -> false;
                });
    }
}
