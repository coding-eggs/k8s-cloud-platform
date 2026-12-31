package com.coding.k8score.converter.impl.workload;

import com.coding.common.models.k8s.dto.*;
import com.coding.k8score.util.QuantityUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.api.model.apps.*;

import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;

/**
 * WorkloadDTO ⇄ Deployment / StatefulSet / DaemonSet（一个 DTO 三种 kind）。
 * 全字段 1:1 映射（纯适配器，无业务校验）：podTemplate 承载完整 PodSpec，
 * strategy/volumeClaimTemplates/serviceName 按 kind 感知。
 */
public class WorkloadConverter {

    public static final String KIND_DEPLOYMENT = "deployment";
    public static final String KIND_STATEFULSET = "statefulset";
    public static final String KIND_DAEMONSET = "daemonset";

    /** Calico 固定 IP 注解（pod template 级）：JSON 数组，如 ["10.48.0.5","fd00::5"] */
    public static final String ANNOTATION_IP_ADDRS = "cni.projectcalico.org/ipAddrs";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    // ==================== revert（K8s 对象 → DTO） ====================

    /**
     * 将 Deployment 转换为 平台资源视图。
     *
     * @param d 集群返回的资源对象
     * @return 转换后的 WorkloadDTO
     */
    public WorkloadDTO revert(Deployment d) {
        WorkloadDTO dto = base(d.getMetadata(), KIND_DEPLOYMENT, d.getSpec() != null ? d.getSpec().getTemplate() : null);
        if (d.getSpec() != null) {
            dto.setReplicas(d.getSpec().getReplicas());
            dto.setMinReadySeconds(d.getSpec().getMinReadySeconds());
            dto.setPaused(d.getSpec().getPaused());
            dto.setStrategy(fromDeploymentStrategy(d.getSpec().getStrategy()));
            dto.setSelector(matchLabels(d.getSpec().getSelector()));
        }
        if (d.getStatus() != null) {
            // 平台的就绪副本字段取 Deployment 的可用副本数，终止中的副本单独展示。
            dto.setReadyReplicas(d.getStatus().getAvailableReplicas());
            dto.setTerminatingReplicas(d.getStatus().getTerminatingReplicas());
            dto.setStatusReason(conditionsReason(d.getStatus().getConditions(),
                    DeploymentCondition::getType, DeploymentCondition::getStatus,
                    DeploymentCondition::getReason, DeploymentCondition::getMessage));
        }
        return dto;
    }

    /**
     * 将 StatefulSet 转换为 平台资源视图。
     *
     * @param s 集群返回的资源对象
     * @return 转换后的 WorkloadDTO
     */
    public WorkloadDTO revert(StatefulSet s) {
        WorkloadDTO dto = base(s.getMetadata(), KIND_STATEFULSET, s.getSpec() != null ? s.getSpec().getTemplate() : null);
        if (s.getSpec() != null) {
            dto.setReplicas(s.getSpec().getReplicas());
            dto.setServiceName(s.getSpec().getServiceName());
            dto.setMinReadySeconds(s.getSpec().getMinReadySeconds());
            dto.setPodManagementPolicy(s.getSpec().getPodManagementPolicy());
            // 分别保留 StatefulSet 删除和缩容两种场景的 PVC 回收策略。
            dto.setPersistentVolumeClaimRetentionPolicy(fromPvcRetentionPolicy(s.getSpec().getPersistentVolumeClaimRetentionPolicy()));
            dto.setOrdinals(fromOrdinals(s.getSpec().getOrdinals()));
            // 还原 StatefulSet 更新类型以及滚动更新时的分区和不可用数量配置。
            dto.setStrategy(fromStatefulSetUpdateStrategy(s.getSpec().getUpdateStrategy()));
            // 按卷申请模板读取存储需求并换算基础单位，实际 PVC 的占用量不在此处计算。
            dto.setVolumeClaimTemplates(fromPvcTemplates(s.getSpec().getVolumeClaimTemplates()));
            // 供关联查询使用的选择器只取 matchLabels，不展开 matchExpressions。
            dto.setSelector(matchLabels(s.getSpec().getSelector()));
        }
        if (s.getStatus() != null) {
            // 与 Deployment 一样，平台就绪副本字段展示满足可用条件的副本数。
            dto.setReadyReplicas(s.getStatus().getAvailableReplicas());
            dto.setStatusReason(conditionsReason(s.getStatus().getConditions(),
                    StatefulSetCondition::getType, StatefulSetCondition::getStatus,
                    StatefulSetCondition::getReason, StatefulSetCondition::getMessage));
        }
        return dto;
    }

    /**
     * 将 DaemonSet 转换为 平台资源视图。
     *
     * @param ds 集群返回的资源对象
     * @return 转换后的 WorkloadDTO
     */
    public WorkloadDTO revert(DaemonSet ds) {
        WorkloadDTO dto = base(ds.getMetadata(), KIND_DAEMONSET, ds.getSpec() != null ? ds.getSpec().getTemplate() : null);
        if (ds.getSpec() != null) {
            dto.setStrategy(fromDaemonSetUpdateStrategy(ds.getSpec().getUpdateStrategy()));
            dto.setSelector(matchLabels(ds.getSpec().getSelector()));
        }
        if (ds.getStatus() != null) {
            // DaemonSet 取可用节点数作为就绪副本数，与其他工作负载的可用性口径对应。
            dto.setReadyReplicas(ds.getStatus().getNumberAvailable());
            dto.setStatusReason(conditionsReason(ds.getStatus().getConditions(),
                    DaemonSetCondition::getType, DaemonSetCondition::getStatus,
                    DaemonSetCondition::getReason, DaemonSetCondition::getMessage));
        }

        return dto;
    }

    /** 汇总不同工作负载共用的元数据和 Pod 模板配置。 */
    private WorkloadDTO base(ObjectMeta meta, String kind, PodTemplateSpec template) {
        WorkloadDTO dto = new WorkloadDTO();
        if (meta != null) {
            dto.setUid(meta.getUid());
            dto.setName(meta.getName());
            dto.setNamespace(meta.getNamespace());
            dto.setLabels(meta.getLabels());
            if (meta.getAnnotations() != null && !meta.getAnnotations().isEmpty()) {
                Map<String, Object> ann = new HashMap<>(meta.getAnnotations());
                dto.setAnnotations(ann);
            }
            if (meta.getOwnerReferences() != null && !meta.getOwnerReferences().isEmpty()) {
                dto.setOwnerReferences(meta.getOwnerReferences().stream().map(this::fromOwnerReference).toList());
            }
            if (meta.getAnnotations() != null && meta.getAnnotations().get("description") != null) {
                dto.setDescription(String.valueOf(meta.getAnnotations().get("description")));
            }
            if (meta.getCreationTimestamp() != null) {
                dto.setCreationTime(meta.getCreationTimestamp());
            }
        }
        dto.setKind(kind);
        if (template == null || template.getSpec() == null) {
            return dto;
        }
        // 列表摘要只展示普通容器的镜像，初始化容器仍在完整 Pod 规格中返回。
        PodSpec spec = template.getSpec();
        if (spec.getContainers() != null) {
            dto.setImages(spec.getContainers().stream().map(Container::getImage).toList());
        }
        PodTemplateDTO pt = new PodTemplateDTO();
        ObjectMeta templateMeta = template.getMetadata();
        if (templateMeta != null) {
            pt.setLabels(templateMeta.getLabels());
            // 只修改模板注解的副本，避免影响集群返回的原对象。
            if (templateMeta.getAnnotations() != null && !templateMeta.getAnnotations().isEmpty()) {
                pt.setAnnotations(new HashMap<>(templateMeta.getAnnotations()));
            }
        }
        // 可识别的地址移入专用字段，无法解析的值留在原注解中。
        extractStaticIps(pt);
        // 保留完整 Pod 规格，供详情展示和表单编辑使用。
        pt.setSpec(fromPodSpec(spec));
        dto.setPodTemplate(pt);
        return dto;
    }

    /** 解析成功才移除原始键，防止清空固定 IP 后又从普通注解恢复。 */
    private void extractStaticIps(PodTemplateDTO template) {
        Map<String, Object> annotations = template.getAnnotations();
        if (annotations == null || !(annotations.get(ANNOTATION_IP_ADDRS) instanceof String raw) || raw.isBlank()) {
            return;
        }
        List<String> addresses = parseIpAddrs(raw);
        if (addresses == null) {
            return;
        }
        template.setStaticIps(addresses);
        annotations.remove(ANNOTATION_IP_ADDRS);
        if (annotations.isEmpty()) {
            template.setAnnotations(null);
        }
    }

    private OwnerReferenceDTO fromOwnerReference(OwnerReference o) {
        OwnerReferenceDTO d = new OwnerReferenceDTO();
        d.setApiVersion(o.getApiVersion());
        d.setKind(o.getKind());
        d.setName(o.getName());
        d.setController(o.getController());
        return d;
    }

    /** 从 Pod 定义读取工作负载模板字段。 */
    private PodSpecDTO fromPodSpec(PodSpec s) {
        PodSpecDTO d = new PodSpecDTO();
        if (s.getContainers() != null) {
            d.setContainers(s.getContainers().stream().map(this::fromContainer).toList());
        }
        if (s.getInitContainers() != null) {
            d.setInitContainers(s.getInitContainers().stream().map(this::fromContainer).toList());
        }
        d.setServiceAccountName(s.getServiceAccountName());
        d.setNodeName(s.getNodeName());
        d.setNodeSelector(s.getNodeSelector());
        if (s.getAffinity() != null) {
            d.setAffinity(fromAffinity(s.getAffinity()));
        }
        if (s.getTolerations() != null) {
            d.setTolerations(s.getTolerations().stream().map(this::fromToleration).toList());
        }
        if (s.getVolumes() != null) {
            d.setVolumes(s.getVolumes().stream().map(this::fromVolume).toList());
        }
        if (s.getImagePullSecrets() != null) {
            d.setImagePullSecrets(s.getImagePullSecrets().stream()
                    .map(r -> {
                        ImagePullSecretRefDTO x = new ImagePullSecretRefDTO();
                        x.setName(r.getName());
                        return x;
                    })
                    .toList());
        }

        return d;
    }

    /** 从集群容器还原平台配置。 */
    private ContainerDTO fromContainer(Container c) {
        ContainerDTO d = new ContainerDTO();
        d.setName(c.getName());
        d.setImage(c.getImage());
        d.setCommand(c.getCommand());
        d.setArgs(c.getArgs());
        d.setWorkingDir(c.getWorkingDir());
        d.setImagePullPolicy(c.getImagePullPolicy());
        d.setRestartPolicy(c.getRestartPolicy());
        if (c.getEnv() != null) {
            d.setEnvs(c.getEnv().stream().map(this::fromEnv).toList());
        }
        if (c.getEnvFrom() != null) {
            d.setEnvFrom(c.getEnvFrom().stream().map(this::fromEnvFrom).toList());
        }
        if (c.getPorts() != null) {
            d.setPorts(c.getPorts().stream().map(this::fromPort).toList());
        }
        if (c.getResources() != null) {
            d.setResources(fromResources(c.getResources()));
        }
        if (c.getLifecycle() != null) {
            d.setLifecycle(fromLifecycle(c.getLifecycle()));
        }
        if (c.getLivenessProbe() != null) {
            d.setLivenessProbe(fromProbe(c.getLivenessProbe()));
        }
        if (c.getReadinessProbe() != null) {
            d.setReadinessProbe(fromProbe(c.getReadinessProbe()));
        }
        if (c.getStartupProbe() != null) {
            d.setStartupProbe(fromProbe(c.getStartupProbe()));
        }
        if (c.getVolumeMounts() != null) {
            d.setVolumeMounts(c.getVolumeMounts().stream().map(this::fromVolumeMount).toList());
        }
        return d;
    }

    private EnvDTO fromEnv(EnvVar e) {
        EnvDTO d = new EnvDTO();
        d.setName(e.getName());
        d.setValue(e.getValue());
        if (e.getValueFrom() != null) {
            d.setValueFrom(fromValueFrom(e.getValueFrom()));
        }
        return d;
    }

    private ValueFromDTO fromValueFrom(EnvVarSource v) {
        ValueFromDTO d = new ValueFromDTO();
        if (v.getConfigMapKeyRef() != null) {
            ConfigMapKeySelectorDTO x = new ConfigMapKeySelectorDTO();
            x.setName(v.getConfigMapKeyRef().getName());
            x.setKey(v.getConfigMapKeyRef().getKey());
            x.setOptional(v.getConfigMapKeyRef().getOptional());
            d.setConfigMapKeyRef(x);
        }
        if (v.getSecretKeyRef() != null) {
            SecretKeySelectorDTO x = new SecretKeySelectorDTO();
            x.setName(v.getSecretKeyRef().getName());
            x.setKey(v.getSecretKeyRef().getKey());
            x.setOptional(v.getSecretKeyRef().getOptional());
            d.setSecretKeyRef(x);
        }
        if (v.getFieldRef() != null) {
            ObjectFieldSelectorDTO x = new ObjectFieldSelectorDTO();
            x.setApiVersion(v.getFieldRef().getApiVersion());
            x.setFieldPath(v.getFieldRef().getFieldPath());
            d.setFieldRef(x);
        }
        return d;
    }

    private EnvFromDTO fromEnvFrom(EnvFromSource f) {
        EnvFromDTO d = new EnvFromDTO();
        d.setPrefix(f.getPrefix());
        if (f.getConfigMapRef() != null) {
            ConfigMapRefDTO x = new ConfigMapRefDTO();
            x.setName(f.getConfigMapRef().getName());
            x.setOptional(f.getConfigMapRef().getOptional());
            d.setConfigMapRef(x);
        }
        if (f.getSecretRef() != null) {
            SecretRefDTO x = new SecretRefDTO();
            x.setName(f.getSecretRef().getName());
            x.setOptional(f.getSecretRef().getOptional());
            d.setSecretRef(x);
        }
        return d;
    }

    private PortDTO fromPort(ContainerPort p) {
        PortDTO d = new PortDTO();
        d.setContainerPort(p.getContainerPort());
        d.setProtocol(p.getProtocol());
        d.setName(p.getName());
        return d;
    }

    private ResourcesDTO fromResources(ResourceRequirements r) {
        ResourcesDTO d = new ResourcesDTO();
        d.setLimits(fromQuantities(r.getLimits()));
        d.setRequests(fromQuantities(r.getRequests()));
        return d;
    }

    private LifecycleDTO fromLifecycle(Lifecycle l) {
        LifecycleDTO d = new LifecycleDTO();
        if (l.getPostStart() != null) {
            d.setPostStart(fromHandler(l.getPostStart()));
        }
        if (l.getPreStop() != null) {
            d.setPreStop(fromHandler(l.getPreStop()));
        }
        return d;
    }

    private HandlerDTO fromHandler(LifecycleHandler h) {
        HandlerDTO d = new HandlerDTO();
        if (h.getExec() != null) {
            ExecActionDTO x = new ExecActionDTO();
            x.setCommand(h.getExec().getCommand());
            d.setExec(x);
        }
        if (h.getHttpGet() != null) {
            HttpGetActionDTO x = new HttpGetActionDTO();
            x.setPort(h.getHttpGet().getPort() != null ? h.getHttpGet().getPort().getIntVal() : null);
            x.setPath(h.getHttpGet().getPath());
            x.setScheme(h.getHttpGet().getScheme());
            d.setHttpGet(x);
        }
        if (h.getSleep() != null) {
            SleepActionDTO x = new SleepActionDTO();
            x.setSeconds(h.getSleep().getSeconds());
            d.setSleep(x);
        }
        return d;
    }

    private ProbeDTO fromProbe(Probe p) {
        ProbeDTO d = new ProbeDTO();
        if (p.getHttpGet() != null) {
            HttpGetActionDTO x = new HttpGetActionDTO();
            x.setPort(p.getHttpGet().getPort() != null ? p.getHttpGet().getPort().getIntVal() : null);
            x.setPath(p.getHttpGet().getPath());
            x.setScheme(p.getHttpGet().getScheme());
            d.setHttpGet(x);
        }
        if (p.getTcpSocket() != null) {
            TCPSocketActionDTO x = new TCPSocketActionDTO();
            x.setPort(p.getTcpSocket().getPort() != null ? p.getTcpSocket().getPort().getIntVal() : null);
            d.setTcpSocket(x);
        }
        if (p.getExec() != null) {
            ExecActionDTO x = new ExecActionDTO();
            x.setCommand(p.getExec().getCommand());
            d.setExec(x);
        }
        d.setInitialDelaySeconds(p.getInitialDelaySeconds());
        d.setPeriodSeconds(p.getPeriodSeconds());
        d.setTimeoutSeconds(p.getTimeoutSeconds());
        d.setSuccessThreshold(p.getSuccessThreshold());
        d.setFailureThreshold(p.getFailureThreshold());
        return d;
    }

    private VolumeMountDTO fromVolumeMount(VolumeMount m) {
        VolumeMountDTO d = new VolumeMountDTO();
        d.setName(m.getName());
        d.setMountPath(m.getMountPath());
        d.setReadOnly(m.getReadOnly());
        d.setSubPath(m.getSubPath());
        return d;
    }

    private AffinityDTO fromAffinity(Affinity a) {
        AffinityDTO d = new AffinityDTO();
        if (a.getNodeAffinity() != null) {
            d.setNodeAffinity(fromNodeAffinity(a.getNodeAffinity()));
        }
        if (a.getPodAffinity() != null) {
            d.setPodAffinity(fromPodAffinity(a.getPodAffinity()));
        }
        if (a.getPodAntiAffinity() != null) {
            d.setPodAntiAffinity(fromPodAntiAffinity(a.getPodAntiAffinity()));
        }
        return d;
    }

    private NodeAffinityDTO fromNodeAffinity(NodeAffinity n) {
        NodeAffinityDTO d = new NodeAffinityDTO();
        if (n.getRequiredDuringSchedulingIgnoredDuringExecution() != null
                && notEmpty(n.getRequiredDuringSchedulingIgnoredDuringExecution().getNodeSelectorTerms())) {
            NodeSelectorDTO req = new NodeSelectorDTO();
            req.setNodeSelectorTerms(n.getRequiredDuringSchedulingIgnoredDuringExecution().getNodeSelectorTerms()
                    .stream().map(this::fromNodeSelectorTerm).toList());
            d.setRequired(req);
        }
        if (n.getPreferredDuringSchedulingIgnoredDuringExecution() != null) {
            d.setPreferred(n.getPreferredDuringSchedulingIgnoredDuringExecution().stream().map(p -> {
                PreferredSchedulingTermDTO x = new PreferredSchedulingTermDTO();
                x.setWeight(p.getWeight());
                x.setPreference(fromNodeSelectorTerm(p.getPreference()));
                return x;
            }).toList());
        }

        return d;
    }

    private NodeSelectorTermDTO fromNodeSelectorTerm(NodeSelectorTerm t) {
        NodeSelectorTermDTO d = new NodeSelectorTermDTO();
        if (t.getMatchExpressions() != null) {
            d.setMatchExpressions(t.getMatchExpressions().stream().map(this::fromRequirement).toList());
        }
        if (t.getMatchFields() != null) {
            d.setMatchFields(t.getMatchFields().stream().map(this::fromRequirement).toList());
        }
        return d;
    }

    private NodeSelectorRequirementDTO fromRequirement(NodeSelectorRequirement r) {
        NodeSelectorRequirementDTO d = new NodeSelectorRequirementDTO();
        d.setKey(r.getKey());
        d.setOperator(r.getOperator());
        d.setValues(r.getValues());
        return d;
    }

    private PodAntiAffinityDTO fromPodAntiAffinity(PodAntiAffinity p) {
        PodAntiAffinityDTO d = new PodAntiAffinityDTO();
        if (p.getRequiredDuringSchedulingIgnoredDuringExecution() != null) {
            d.setRequired(p.getRequiredDuringSchedulingIgnoredDuringExecution().stream().map(this::fromPodAffinityTerm).toList());
        }
        if (p.getPreferredDuringSchedulingIgnoredDuringExecution() != null) {
            d.setPreferred(p.getPreferredDuringSchedulingIgnoredDuringExecution().stream().map(w -> {
                WeightedPodAffinityTermDTO x = new WeightedPodAffinityTermDTO();
                x.setWeight(w.getWeight());
                x.setPodAffinityTerm(fromPodAffinityTerm(w.getPodAffinityTerm()));
                return x;
            }).toList());
        }
        return d;
    }

    private PodAffinityDTO fromPodAffinity(PodAffinity p) {
        PodAffinityDTO d = new PodAffinityDTO();
        if (p.getRequiredDuringSchedulingIgnoredDuringExecution() != null) {
            d.setRequired(p.getRequiredDuringSchedulingIgnoredDuringExecution().stream().map(this::fromPodAffinityTerm).toList());
        }
        if (p.getPreferredDuringSchedulingIgnoredDuringExecution() != null) {
            d.setPreferred(p.getPreferredDuringSchedulingIgnoredDuringExecution().stream().map(w -> {
                WeightedPodAffinityTermDTO x = new WeightedPodAffinityTermDTO();
                x.setWeight(w.getWeight());
                x.setPodAffinityTerm(fromPodAffinityTerm(w.getPodAffinityTerm()));
                return x;
            }).toList());
        }
        return d;
    }

    private PodAffinityTermDTO fromPodAffinityTerm(PodAffinityTerm t) {
        PodAffinityTermDTO d = new PodAffinityTermDTO();
        d.setNamespaces(t.getNamespaces());
        d.setTopologyKey(t.getTopologyKey());
        if (t.getLabelSelector() != null && t.getLabelSelector().getMatchLabels() != null) {
            d.setMatchLabels(t.getLabelSelector().getMatchLabels());
        }
        return d;
    }

    private TolerationDTO fromToleration(Toleration t) {
        TolerationDTO d = new TolerationDTO();
        d.setKey(t.getKey());
        d.setOperator(t.getOperator());
        d.setValue(t.getValue());
        d.setEffect(t.getEffect());
        d.setTolerationSeconds(t.getTolerationSeconds());
        return d;
    }

    /** 将 Kubernetes 卷及其来源配置还原为平台卷描述。 */
    private VolumeDTO fromVolume(Volume v) {
        VolumeDTO d = new VolumeDTO();
        d.setName(v.getName());
        if (v.getEmptyDir() != null) {
            EmptyDirVolumeDTO x = new EmptyDirVolumeDTO();
            x.setMedium(v.getEmptyDir().getMedium());
            x.setSizeLimit(QuantityUtil.toBase(v.getEmptyDir().getSizeLimit()));
            d.setType("emptyDir");
            d.setEmptyDir(x);
        } else if (v.getConfigMap() != null) {
            ConfigMapVolumeDTO x = new ConfigMapVolumeDTO();
            x.setName(v.getConfigMap().getName());
            if (v.getConfigMap().getItems() != null) {
                x.setItems(v.getConfigMap().getItems().stream().map(this::fromKeyToPath).toList());
            }
            d.setType("configMap");
            d.setConfigMap(x);
        } else if (v.getSecret() != null) {
            SecretVolumeDTO x = new SecretVolumeDTO();
            x.setSecretName(v.getSecret().getSecretName());
            if (v.getSecret().getItems() != null) {
                x.setItems(v.getSecret().getItems().stream().map(this::fromKeyToPath).toList());
            }
            d.setType("secret");
            d.setSecret(x);
        } else if (v.getPersistentVolumeClaim() != null) {
            PvcVolumeDTO x = new PvcVolumeDTO();
            x.setClaimName(v.getPersistentVolumeClaim().getClaimName());
            d.setType("persistentVolumeClaim");
            d.setPersistentVolumeClaim(x);
        } else if (v.getHostPath() != null) {
            HostPathVolumeDTO x = new HostPathVolumeDTO();
            x.setPath(v.getHostPath().getPath());
            x.setType(v.getHostPath().getType());
            d.setType("hostPath");
            d.setHostPath(x);
        } else if (v.getProjected() != null) {
            d.setType("projected");
            // 编辑、网格切换等操作会写回整份模板，读取时保留来源顺序和证书选择条件。
            d.setProjected(fromProjected(v.getProjected()));
        } else if (v.getDownwardAPI() != null) {
            d.setType("downwardAPI");
            d.setDownwardAPI(fromDownwardAPI(v.getDownwardAPI()));
        } else if (v.getCsi() != null) {
            d.setType("csi");
            d.setCsi(fromCsi(v.getCsi()));
        } else if (v.getNfs() != null) {
            d.setType("nfs");
            d.setNfs(fromNfs(v.getNfs()));
        }
        return d;
    }

    private ProjectedVolumeDTO fromProjected(ProjectedVolumeSource s) {
        ProjectedVolumeDTO d = new ProjectedVolumeDTO();
        d.setDefaultMode(s.getDefaultMode());
        if (s.getSources() != null) {
            // 每个来源独立回填，不能将同类型的多条配置合并。
            d.setSources(s.getSources().stream().map(this::fromProjectedSource).toList());
        }
        return d;
    }

    /** 转换投射卷中的单个数据来源。 */
    private ProjectedSourceDTO fromProjectedSource(VolumeProjection p) {
        ProjectedSourceDTO d = new ProjectedSourceDTO();
        if (p.getServiceAccountToken() != null) {
            ServiceAccountTokenProjectionDTO x = new ServiceAccountTokenProjectionDTO();
            x.setAudience(p.getServiceAccountToken().getAudience());
            x.setExpirationSeconds(p.getServiceAccountToken().getExpirationSeconds());
            x.setPath(p.getServiceAccountToken().getPath());
            d.setServiceAccountToken(x);
        }
        if (p.getConfigMap() != null) {
            ConfigMapProjectionDTO x = new ConfigMapProjectionDTO();
            x.setName(p.getConfigMap().getName());
            x.setOptional(p.getConfigMap().getOptional());
            if (p.getConfigMap().getItems() != null) {
                // 按声明顺序回填键、相对路径和单个文件的权限，未指定时仍由集群投影全部键。
                x.setItems(p.getConfigMap().getItems().stream().map(this::fromKeyToPath).toList());
            }
            d.setConfigMap(x);
        }
        if (p.getSecret() != null) {
            SecretProjectionDTO x = new SecretProjectionDTO();
            x.setName(p.getSecret().getName());
            x.setOptional(p.getSecret().getOptional());
            if (p.getSecret().getItems() != null) {
                // 回填的是键与文件的对应关系，不读取 Secret 中的实际内容。
                x.setItems(p.getSecret().getItems().stream().map(this::fromKeyToPath).toList());
            }
            d.setSecret(x);
        }
        if (p.getDownwardAPI() != null) {
            DownwardAPIProjectionDTO x = new DownwardAPIProjectionDTO();
            if (p.getDownwardAPI().getItems() != null) {
                // 还原 Pod 字段或容器资源引用，资源除数按平台表单使用的基础单位回填。
                x.setItems(p.getDownwardAPI().getItems().stream().map(this::fromDownwardAPIFile).toList());
            }
            d.setDownwardAPI(x);
        }
        if (p.getClusterTrustBundle() != null) {
            ClusterTrustBundleProjectionDTO x = new ClusterTrustBundleProjectionDTO();
            x.setName(p.getClusterTrustBundle().getName());
            x.setSignerName(p.getClusterTrustBundle().getSignerName());
            // signerName 下显式空选择器匹配全部，未设置则不匹配，回填时保留两种状态。
            x.setLabelSelector(fromLabelSelector(p.getClusterTrustBundle().getLabelSelector()));
            x.setOptional(p.getClusterTrustBundle().getOptional());
            x.setPath(p.getClusterTrustBundle().getPath());
            d.setClusterTrustBundle(x);
        }
        if (p.getPodCertificate() != null) {
            PodCertificateProjectionDTO x = new PodCertificateProjectionDTO();
            x.setSignerName(p.getPodCertificate().getSignerName());
            x.setKeyType(p.getPodCertificate().getKeyType());
            x.setCredentialBundlePath(p.getPodCertificate().getCredentialBundlePath());
            x.setKeyPath(p.getPodCertificate().getKeyPath());
            x.setCertificateChainPath(p.getPodCertificate().getCertificateChainPath());
            x.setMaxExpirationSeconds(p.getPodCertificate().getMaxExpirationSeconds());
            x.setUserAnnotations(p.getPodCertificate().getUserAnnotations());
            d.setPodCertificate(x);
        }
        return d;
    }

    /** 在资源转换中将 LabelSelector 映射为 LabelSelectorDTO，输入为 null 时返回 null。 */
    private LabelSelectorDTO fromLabelSelector(LabelSelector ls) {
        if (ls == null) {
            return null;
        }
        LabelSelectorDTO d = new LabelSelectorDTO();
        d.setMatchLabels(ls.getMatchLabels());
        if (ls.getMatchExpressions() != null) {
            d.setMatchExpressions(ls.getMatchExpressions().stream().map(r -> {
                NodeSelectorRequirementDTO x = new NodeSelectorRequirementDTO();
                x.setKey(r.getKey());
                x.setOperator(r.getOperator());
                x.setValues(r.getValues());
                return x;
            }).toList());
        }
        return d;
    }

    private DownwardAPIVolumeDTO fromDownwardAPI(DownwardAPIVolumeSource s) {
        DownwardAPIVolumeDTO d = new DownwardAPIVolumeDTO();
        d.setDefaultMode(s.getDefaultMode());
        if (s.getItems() != null) {
            d.setItems(s.getItems().stream().map(this::fromDownwardAPIFile).toList());
        }
        return d;
    }

    private DownwardAPIVolumeFileDTO fromDownwardAPIFile(DownwardAPIVolumeFile f) {
        DownwardAPIVolumeFileDTO d = new DownwardAPIVolumeFileDTO();
        d.setPath(f.getPath());
        d.setMode(f.getMode());
        if (f.getFieldRef() != null) {
            ObjectFieldSelectorDTO x = new ObjectFieldSelectorDTO();
            x.setApiVersion(f.getFieldRef().getApiVersion());
            x.setFieldPath(f.getFieldRef().getFieldPath());
            d.setFieldRef(x);
        }
        if (f.getResourceFieldRef() != null) {
            ResourceFieldSelectorDTO x = new ResourceFieldSelectorDTO();
            x.setContainerName(f.getResourceFieldRef().getContainerName());
            x.setDivisor(QuantityUtil.toBase(f.getResourceFieldRef().getDivisor()));
            x.setResource(f.getResourceFieldRef().getResource());
            d.setResourceFieldRef(x);
        }
        return d;
    }

    private CsiVolumeDTO fromCsi(CSIVolumeSource s) {
        CsiVolumeDTO d = new CsiVolumeDTO();
        d.setDriver(s.getDriver());
        d.setReadOnly(s.getReadOnly());
        d.setFsType(s.getFsType());
        d.setVolumeAttributes(s.getVolumeAttributes());
        if (s.getNodePublishSecretRef() != null) {
            LocalObjectReferenceDTO x = new LocalObjectReferenceDTO();
            x.setName(s.getNodePublishSecretRef().getName());
            d.setNodePublishSecretRef(x);
        }
        return d;
    }

    private NfsVolumeDTO fromNfs(NFSVolumeSource s) {
        NfsVolumeDTO d = new NfsVolumeDTO();
        d.setServer(s.getServer());
        d.setPath(s.getPath());
        d.setReadOnly(s.getReadOnly());
        return d;
    }

    private KeyToPathDTO fromKeyToPath(KeyToPath i) {
        KeyToPathDTO d = new KeyToPathDTO();
        d.setKey(i.getKey());
        d.setPath(i.getPath());
        d.setMode(i.getMode());
        return d;
    }

    private static String rollingValue(IntOrString value) {
        if (value == null) {
            return null;
        }
        return value.getIntVal() == null ? value.getStrVal() : value.getIntVal().toString();
    }

    /** 在资源转换中将 DeploymentStrategy 映射为 StrategyDTO，输入为 null 时返回 null。 */
    private StrategyDTO fromDeploymentStrategy(DeploymentStrategy s) {
        if (s == null) {
            return null;
        }
        StrategyDTO d = new StrategyDTO();
        d.setType(s.getType());
        if (s.getRollingUpdate() != null) {
            RollingUpdateDTO r = new RollingUpdateDTO();
            r.setMaxSurge(rollingValue(s.getRollingUpdate().getMaxSurge()));
            r.setMaxUnavailable(rollingValue(s.getRollingUpdate().getMaxUnavailable()));
            d.setRollingUpdate(r);
        }
        return d;
    }

    /** 在资源转换中将 StatefulSetUpdateStrategy 映射为 StrategyDTO，输入为 null 时返回 null。 */
    private StrategyDTO fromStatefulSetUpdateStrategy(StatefulSetUpdateStrategy s) {
        if (s == null) {
            return null;
        }
        StrategyDTO d = new StrategyDTO();
        d.setType(s.getType());
        RollingUpdateStatefulSetStrategy ru = s.getRollingUpdate();
        if (ru != null && (ru.getPartition() != null || ru.getMaxUnavailable() != null)) {
            RollingUpdateDTO r = new RollingUpdateDTO();
            r.setMaxUnavailable(ru.getMaxUnavailable() != null ? ru.getMaxUnavailable().getStrVal() : null);
            r.setPartition(ru.getPartition());
            d.setRollingUpdate(r);
        }
        return d;
    }

    /** 在资源转换中将 DaemonSetUpdateStrategy 映射为 StrategyDTO，输入为 null 时返回 null。 */
    private StrategyDTO fromDaemonSetUpdateStrategy(DaemonSetUpdateStrategy s) {
        if (s == null) {
            return null;
        }
        StrategyDTO d = new StrategyDTO();
        d.setType(s.getType());
        if (s.getRollingUpdate() != null && s.getRollingUpdate().getMaxUnavailable() != null) {
            RollingUpdateDTO r = new RollingUpdateDTO();
            r.setMaxUnavailable(s.getRollingUpdate().getMaxUnavailable().getStrVal());
            d.setRollingUpdate(r);
        }
        return d;
    }

    private List<PvcTemplateDTO> fromPvcTemplates(List<PersistentVolumeClaim> list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        return list.stream().map(t -> {
            PvcTemplateDTO d = new PvcTemplateDTO();
            d.setName(t.getMetadata() != null ? t.getMetadata().getName() : null);
            if (t.getSpec() != null) {
                d.setAccessModes(t.getSpec().getAccessModes());
                d.setStorageClassName(t.getSpec().getStorageClassName());
                d.setVolumeMode(t.getSpec().getVolumeMode());
                if (t.getSpec().getResources() != null && t.getSpec().getResources().getRequests() != null
                        && t.getSpec().getResources().getRequests().get("storage") != null) {
                    d.setStorage(QuantityUtil.toBase(t.getSpec().getResources().getRequests().get("storage")));

                }
            }
            return d;
        }).toList();
    }

    /** 在资源转换中将 StatefulSetPersistentVolumeClaimRetentionPolicy 映射为 PersistentVolumeClaimRetentionPolicyDTO，输入为 null 时返回 null。 */
    private PersistentVolumeClaimRetentionPolicyDTO fromPvcRetentionPolicy(StatefulSetPersistentVolumeClaimRetentionPolicy in) {
        if (in == null) {
            return null;
        }
        PersistentVolumeClaimRetentionPolicyDTO d = new PersistentVolumeClaimRetentionPolicyDTO();
        d.setWhenDeleted(in.getWhenDeleted());
        d.setWhenScaled(in.getWhenScaled());
        return d;
    }

    /** 在资源转换中将 StatefulSetOrdinals 映射为 OrdinalsDTO，输入为 null 时返回 null。 */
    private OrdinalsDTO fromOrdinals(StatefulSetOrdinals in) {
        if (in == null) {
            return null;
        }
        OrdinalsDTO d = new OrdinalsDTO();
        d.setStart(in.getStart());
        return d;
    }

    // ==================== convert（DTO → K8s 对象，按 kind 分发） ====================

    /** 将平台工作负载配置转换为 Deployment。 */
    public Deployment convertDeployment(WorkloadDTO dto) {
        return new DeploymentBuilder()
                .withNewMetadata()
                .withName(dto.getName()).withNamespace(dto.getNamespace())
                .withLabels(effectiveLabels(dto)).withAnnotations(effectiveAnnotations(dto))
                .endMetadata()
                .withNewSpec()
                .withReplicas(dto.getReplicas() != null ? dto.getReplicas() : 1)
                .withMinReadySeconds(dto.getMinReadySeconds())
                .withPaused(dto.getPaused())
                .withSelector(new LabelSelectorBuilder().withMatchLabels(selectorLabels(dto)).build())
                .withStrategy(toDeploymentStrategy(dto.getStrategy()))
                .withTemplate(buildTemplate(dto))
                .endSpec()
                .build();
    }

    /** 构建有状态工作负载的资源定义。 */
    public StatefulSet convertStatefulSet(WorkloadDTO dto) {
        return new StatefulSetBuilder()
                .withNewMetadata()
                .withName(dto.getName())
                .withNamespace(dto.getNamespace())
                .withLabels(effectiveLabels(dto))
                .withAnnotations(effectiveAnnotations(dto))
                .endMetadata()
                .withNewSpec()
                .withReplicas(dto.getReplicas() != null ? dto.getReplicas() : 1)
                .withServiceName(hasText(dto.getServiceName()) ? dto.getServiceName() : dto.getName())
                .withMinReadySeconds(dto.getMinReadySeconds())
                .withPodManagementPolicy(dto.getPodManagementPolicy())
                .withPersistentVolumeClaimRetentionPolicy(toPvcRetentionPolicy(dto.getPersistentVolumeClaimRetentionPolicy()))
                .withOrdinals(toOrdinals(dto.getOrdinals()))
                .withSelector(new LabelSelectorBuilder().withMatchLabels(selectorLabels(dto)).build())
                .withUpdateStrategy(toStatefulSetUpdateStrategy(dto.getStrategy()))
                .withTemplate(buildTemplate(dto))
                .withVolumeClaimTemplates(toPvcTemplates(dto.getVolumeClaimTemplates()))
                .endSpec()
                .build();
    }

    /** 构建按节点运行的工作负载定义。 */
    public DaemonSet convertDaemonSet(WorkloadDTO dto) {
        return new DaemonSetBuilder()
                .withNewMetadata().withName(dto.getName()).withNamespace(dto.getNamespace())
                .withLabels(effectiveLabels(dto)).withAnnotations(effectiveAnnotations(dto))
                .endMetadata()
                .withNewSpec()
                .withSelector(new LabelSelectorBuilder().withMatchLabels(selectorLabels(dto)).build())
                .withUpdateStrategy(toDaemonSetUpdateStrategy(dto.getStrategy()))
                .withTemplate(buildTemplate(dto))
                .endSpec()
                .build();
    }

    /** 从工作负载配置组装 Pod 模板。 */
    public PodTemplateSpec buildTemplate(WorkloadDTO dto) {
        PodTemplateDTO pt = dto.getPodTemplate() != null ? dto.getPodTemplate() : new PodTemplateDTO();
        Map<String, String> tplLabels = effectiveLabels(dto); // app=name + 用户 labels
        if (pt.getLabels() != null) {
            tplLabels.putAll(pt.getLabels());
        }
        // 固定 IP 由专用字段生成。完整更新时另行核对无法解析的线上原值。
        Map<String, String> tplAnn = withIpAddrs(toAnnotations(pt.getAnnotations()), pt.getStaticIps());
        return new PodTemplateSpecBuilder()
                .withNewMetadata()
                .withLabels(tplLabels)
                .withAnnotations(tplAnn)
                .endMetadata()
                .withSpec(buildPodSpec(pt.getSpec() != null ? pt.getSpec() : new PodSpecDTO()))
                .build();
    }

    /** staticIps 非空 → 写 ipAddrs 注解；为空 → 移除该 key（其余注解 key 不动） */
    private Map<String, String> withIpAddrs(Map<String, String> ann, List<String> staticIps) {
        boolean has = staticIps != null && !staticIps.isEmpty();
        if (ann == null && !has) {
            return null;
        }
        if (ann == null) {
            ann = new LinkedHashMap<>();
        }
        if (has) {
            try {
                ann.put(ANNOTATION_IP_ADDRS, MAPPER.writeValueAsString(staticIps));
            } catch (Exception e) {
                throw new IllegalStateException("staticIps 序列化失败: " + staticIps, e);
            }
        } else {
            ann.remove(ANNOTATION_IP_ADDRS);
        }
        return ann.isEmpty() ? null : ann;
    }

    /**
     * 完整更新时，仅保留表单原样带回且仍与线上一致的未解析注解。
     *
     * @param form 用户提交的 Pod 模板，显式传入地址列表（含空列表）时以专用字段为准
     * @param live 本次更新前读取的线上模板
     * @param updated 转换完成、即将校验并提交的模板
     */
    public void preserveUnparsedIpAddrs(PodTemplateDTO form, PodTemplateSpec live, PodTemplateSpec updated) {
        if (form == null || form.getStaticIps() != null || form.getAnnotations() == null
                || !(form.getAnnotations().get(ANNOTATION_IP_ADDRS) instanceof String raw)) {
            return;
        }
        // 普通注解不能新增或修改固定 IP，也不能把旧表单中的值覆盖回已经变化的模板。
        if (live == null || live.getMetadata() == null || live.getMetadata().getAnnotations() == null
                || !raw.equals(live.getMetadata().getAnnotations().get(ANNOTATION_IP_ADDRS))) {
            return;
        }
        // 可解析的地址已经由 staticIps 管理，专用字段清空后不能从普通注解恢复。
        if (!raw.isBlank() && parseIpAddrs(raw) != null) {
            return;
        }
        Map<String, String> annotations = updated.getMetadata().getAnnotations();
        if (annotations == null) {
            annotations = new LinkedHashMap<>();
            updated.getMetadata().setAnnotations(annotations);
        }
        annotations.put(ANNOTATION_IP_ADDRS, raw);
    }

    /** ipAddrs 注解 JSON 数组 → List<String>；格式非法返回 null（调用方保留原注解） */
    private List<String> parseIpAddrs(String raw) {
        try {
            List<?> arr = MAPPER.readValue(raw, List.class);
            List<String> out = new ArrayList<>();
            for (Object o : arr) {
                if (o != null) {
                    out.add(String.valueOf(o));
                }
            }
            return out;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * PodTemplateDTO.annotations 为 Map<String,Object>，fabric8 为 Map<String,String>（泛型不变性），逐值转 String
     */
    private Map<String, String> toAnnotations(Map<String, Object> m) {
        if (m == null || m.isEmpty()) {
            return null;
        }
        Map<String, String> r = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            r.put(e.getKey(), e.getValue() != null ? String.valueOf(e.getValue()) : null);
        }
        return r;
    }

    /** 将工作负载模板转换为集群的 Pod 定义。 */
    private PodSpec buildPodSpec(PodSpecDTO s) {
        PodSpecBuilder b = new PodSpecBuilder();
        if (notEmpty(s.getContainers())) {
            b.withContainers(s.getContainers().stream().map(this::toContainer).toList());
        }
        if (notEmpty(s.getInitContainers())) {
            b.withInitContainers(s.getInitContainers().stream().map(this::toContainer).toList());
        }
        if (hasText(s.getServiceAccountName())) {
            b.withServiceAccountName(s.getServiceAccountName());
        }
        if (hasText(s.getNodeName())) {
            b.withNodeName(s.getNodeName());
        }
        if (s.getNodeSelector() != null && !s.getNodeSelector().isEmpty()) {
            b.withNodeSelector(s.getNodeSelector());
        }
        if (s.getAffinity() != null) {
            b.withAffinity(toAffinity(s.getAffinity()));
        }
        if (notEmpty(s.getTolerations())) {
            b.withTolerations(s.getTolerations().stream().map(this::toToleration).toList());
        }
        if (notEmpty(s.getVolumes())) {
            b.withVolumes(s.getVolumes().stream().map(this::toVolume).toList());
        }
        if (notEmpty(s.getImagePullSecrets())) {
            b.withImagePullSecrets(s.getImagePullSecrets().stream()
                    .map(r -> new LocalObjectReferenceBuilder().withName(r.getName()).build())
                    .toList());
        }
        return b.build();
    }

    /** 转换容器定义及其关联配置。 */
    private Container toContainer(ContainerDTO c) {
        ContainerBuilder b = new ContainerBuilder();
        if (hasText(c.getName())) {
            b.withName(c.getName());
        }
        if (hasText(c.getImage())) {
            b.withImage(c.getImage());
        }
        if (notEmpty(c.getCommand())) {
            b.withCommand(c.getCommand());
        }
        if (notEmpty(c.getArgs())) {
            b.withArgs(c.getArgs());
        }
        if (hasText(c.getWorkingDir())) {
            b.withWorkingDir(c.getWorkingDir());
        }
        if (hasText(c.getRestartPolicy())) {
            b.withRestartPolicy(c.getRestartPolicy());
        }
        if (hasText(c.getImagePullPolicy())) {
            b.withImagePullPolicy(c.getImagePullPolicy());
        }
        if (notEmpty(c.getEnvs())) {
            b.withEnv(c.getEnvs().stream().map(this::toEnv).toList());
        }
        if (notEmpty(c.getEnvFrom())) {
            b.withEnvFrom(c.getEnvFrom().stream().map(this::toEnvFrom).toList());
        }
        if (notEmpty(c.getPorts())) {
            b.withPorts(c.getPorts().stream().map(this::toPort).toList());
        }
        if (c.getResources() != null) {
            b.withResources(toResources(c.getResources()));
        }
        if (c.getLifecycle() != null) {
            b.withLifecycle(toLifecycle(c.getLifecycle()));
        }
        if (c.getLivenessProbe() != null) {
            b.withLivenessProbe(toProbe(c.getLivenessProbe()));
        }
        if (c.getReadinessProbe() != null) {
            b.withReadinessProbe(toProbe(c.getReadinessProbe()));
        }
        if (c.getStartupProbe() != null) {
            b.withStartupProbe(toProbe(c.getStartupProbe()));
        }
        if (notEmpty(c.getVolumeMounts())) {
            b.withVolumeMounts(c.getVolumeMounts().stream()
                    .map(this::toVolumeMount).toList());
        }
        return b.build();
    }

    private EnvVar toEnv(EnvDTO e) {
        EnvVarBuilder b = new EnvVarBuilder();
        if (hasText(e.getName())) {
            b.withName(e.getName());
        }
        if (e.getValue() != null) {
            b.withValue(e.getValue());
        }
        if (e.getValueFrom() != null) {
            b.withValueFrom(toValueFrom(e.getValueFrom()));
        }
        return b.build();
    }

    /** 生成环境变量的外部引用。 */
    private EnvVarSource toValueFrom(ValueFromDTO v) {
        EnvVarSourceBuilder b = new EnvVarSourceBuilder();
        if (v.getConfigMapKeyRef() != null) {
            b.withConfigMapKeyRef(new ConfigMapKeySelectorBuilder()
                    .withName(v.getConfigMapKeyRef().getName())
                    .withKey(v.getConfigMapKeyRef().getKey())
                    .withOptional(v.getConfigMapKeyRef().getOptional())
                    .build());
        }

        if (v.getSecretKeyRef() != null) {
            b.withSecretKeyRef(new SecretKeySelectorBuilder()
                    .withName(v.getSecretKeyRef().getName())
                    .withKey(v.getSecretKeyRef().getKey())
                    .withOptional(v.getSecretKeyRef().getOptional())
                    .build());
        }

        if (v.getFieldRef() != null) {
            b.withFieldRef(new ObjectFieldSelectorBuilder()
                    .withApiVersion(v.getFieldRef().getApiVersion())
                    .withFieldPath(v.getFieldRef().getFieldPath())
                    .build());
        }

        return b.build();
    }

    private EnvFromSource toEnvFrom(EnvFromDTO f) {
        EnvFromSourceBuilder b = new EnvFromSourceBuilder();
        if (hasText(f.getPrefix())) {
            b.withPrefix(f.getPrefix());
        }
        if (f.getConfigMapRef() != null) {
            b.withConfigMapRef(new ConfigMapEnvSourceBuilder()
                    .withName(f.getConfigMapRef().getName())
                    .withOptional(f.getConfigMapRef().getOptional()).
                    build());
        }

        if (f.getSecretRef() != null) {
            b.withSecretRef(new SecretEnvSourceBuilder()
                    .withName(f.getSecretRef().getName())
                    .withOptional(f.getSecretRef().getOptional())
                    .build());
        }

        return b.build();
    }

    private ContainerPort toPort(PortDTO p) {
        ContainerPortBuilder b = new ContainerPortBuilder();
        if (p.getContainerPort() != null) {
            b.withContainerPort(p.getContainerPort());
        }
        if (hasText(p.getProtocol())) {
            b.withProtocol(p.getProtocol());
        }
        if (hasText(p.getName())) {
            b.withName(p.getName());
        }
        return b.build();
    }

    private ResourceRequirements toResources(ResourcesDTO r) {
        ResourceRequirementsBuilder b = new ResourceRequirementsBuilder();
        if (r.getLimits() != null && !r.getLimits().isEmpty()) {
            b.withLimits(toQuantities(r.getLimits()));
        }
        if (r.getRequests() != null && !r.getRequests().isEmpty()) {
            b.withRequests(toQuantities(r.getRequests()));
        }
        return b.build();
    }

    /**
     * DTO 资源值为基础单位 BigDecimal，fabric8 7.x 为 Quantity，逐值转换
     */
    private Map<String, Quantity> toQuantities(Map<String, BigDecimal> m) {
        return QuantityUtil.fromBaseMap(m);
    }

    /**
     * fabric8 7.x Quantity → DTO 基础单位 BigDecimal
     */
    private Map<String, BigDecimal> fromQuantities(Map<String, Quantity> m) {
        return QuantityUtil.toBaseMap(m);
    }

    private Lifecycle toLifecycle(LifecycleDTO l) {
        LifecycleBuilder b = new LifecycleBuilder();
        if (l.getPostStart() != null) {
            b.withPostStart(toHandler(l.getPostStart()));
        }
        if (l.getPreStop() != null) {
            b.withPreStop(toHandler(l.getPreStop()));
        }
        return b.build();
    }

    private LifecycleHandler toHandler(HandlerDTO h) {
        LifecycleHandlerBuilder b = new LifecycleHandlerBuilder();
        if (h.getExec() != null) {
            b.withExec(new ExecActionBuilder().withCommand(h.getExec().getCommand()).build());
        }
        if (h.getHttpGet() != null) {
            b.withHttpGet(toHttpGet(h.getHttpGet()));
        }
        if (h.getSleep() != null) {
            b.withSleep(new SleepActionBuilder().withSeconds(h.getSleep().getSeconds()).build());
        }
        return b.build();
    }

    /** 组装容器探针及其执行方式。 */
    private Probe toProbe(ProbeDTO p) {
        ProbeBuilder b = new ProbeBuilder();
        if (p.getHttpGet() != null) {
            b.withHttpGet(toHttpGet(p.getHttpGet()));
        }
        if (p.getTcpSocket() != null) {
            b.withTcpSocket(new TCPSocketActionBuilder()
                    .withPort(new IntOrString(p.getTcpSocket().getPort()))
                    .build());
        }
        if (p.getExec() != null) {
            b.withExec(new ExecActionBuilder().withCommand(p.getExec().getCommand()).build());
        }
        if (p.getInitialDelaySeconds() != null) {
            b.withInitialDelaySeconds(p.getInitialDelaySeconds());
        }
        if (p.getPeriodSeconds() != null) {
            b.withPeriodSeconds(p.getPeriodSeconds());
        }
        if (p.getTimeoutSeconds() != null) {
            b.withTimeoutSeconds(p.getTimeoutSeconds());
        }
        if (p.getSuccessThreshold() != null) {
            b.withSuccessThreshold(p.getSuccessThreshold());
        }
        if (p.getFailureThreshold() != null) {
            b.withFailureThreshold(p.getFailureThreshold());
        }
        return b.build();
    }

    private HTTPGetAction toHttpGet(HttpGetActionDTO h) {
        HTTPGetActionBuilder b = new HTTPGetActionBuilder();
        if (h.getPort() != null) {
            b.withPort(new  IntOrString(h.getPort()));
        }
        if (hasText(h.getPath())) {
            b.withPath(h.getPath());
        }
        if (hasText(h.getScheme())) {
            b.withScheme(h.getScheme());
        }
        return b.build();
    }

    private VolumeMount toVolumeMount(VolumeMountDTO m) {
        VolumeMountBuilder b = new VolumeMountBuilder();
        if (hasText(m.getName())) {
            b.withName(m.getName());
        }
        if (hasText(m.getMountPath())) {
            b.withMountPath(m.getMountPath());
        }
        if (m.getReadOnly() != null) {
            b.withReadOnly(m.getReadOnly());
        }
        if (hasText(m.getSubPath())) {
            b.withSubPath(m.getSubPath());
        }
        return b.build();
    }

    private Affinity toAffinity(AffinityDTO a) {
        AffinityBuilder b = new AffinityBuilder();
        if (a.getNodeAffinity() != null) {
            b.withNodeAffinity(toNodeAffinity(a.getNodeAffinity()));
        }
        if (a.getPodAffinity() != null) {
            b.withPodAffinity(toPodAffinity(a.getPodAffinity()));
        }
        if (a.getPodAntiAffinity() != null) {
            b.withPodAntiAffinity(toPodAntiAffinity(a.getPodAntiAffinity()));
        }
        return b.build();
    }

    private NodeAffinity toNodeAffinity(NodeAffinityDTO n) {
        NodeAffinityBuilder b = new NodeAffinityBuilder();
        if (n.getRequired() != null && notEmpty(n.getRequired().getNodeSelectorTerms())) {
            b.withNewRequiredDuringSchedulingIgnoredDuringExecution()
                    .withNodeSelectorTerms(n.getRequired().getNodeSelectorTerms().stream().map(this::toNodeSelectorTerm).toList())
                    .endRequiredDuringSchedulingIgnoredDuringExecution();
        }

        if (notEmpty(n.getPreferred())) {
            b.withPreferredDuringSchedulingIgnoredDuringExecution(n.getPreferred().stream()
                    .map(p -> new PreferredSchedulingTermBuilder()
                            .withWeight(p.getWeight())
                            .withPreference(toNodeSelectorTerm(p.getPreference()))
                            .build())
                    .toList());
        }

        return b.build();
    }

    private NodeSelectorTerm toNodeSelectorTerm(NodeSelectorTermDTO t) {
        NodeSelectorTermBuilder b = new NodeSelectorTermBuilder();
        if (notEmpty(t.getMatchExpressions())) {
            b.withMatchExpressions(t.getMatchExpressions().stream().map(this::toRequirement).toList());
        }
        if (notEmpty(t.getMatchFields())) {
            b.withMatchFields(t.getMatchFields().stream().map(this::toRequirement).toList());
        }
        return b.build();
    }

    private NodeSelectorRequirement toRequirement(NodeSelectorRequirementDTO r) {
        NodeSelectorRequirementBuilder b = new NodeSelectorRequirementBuilder();
        if (hasText(r.getKey())) {
            b.withKey(r.getKey());
        }
        if (hasText(r.getOperator())) {
            b.withOperator(r.getOperator());
        }
        if (r.getValues() != null) {
            b.withValues(r.getValues());
        }
        return b.build();
    }

    private PodAntiAffinity toPodAntiAffinity(PodAntiAffinityDTO p) {
        PodAntiAffinityBuilder b = new PodAntiAffinityBuilder();
        if (notEmpty(p.getRequired())) {
            b.withRequiredDuringSchedulingIgnoredDuringExecution(p.getRequired().stream().map(this::toPodAffinityTerm).toList());
        }
        if (notEmpty(p.getPreferred())) {
            b.withPreferredDuringSchedulingIgnoredDuringExecution(p.getPreferred().stream()
                    .map(w -> new WeightedPodAffinityTermBuilder()
                            .withWeight(w.getWeight())
                            .withPodAffinityTerm(toPodAffinityTerm(w.getPodAffinityTerm()))
                            .build())
                    .toList());
        }

        return b.build();
    }

    private PodAffinity toPodAffinity(PodAffinityDTO p) {
        PodAffinityBuilder b = new PodAffinityBuilder();
        if (notEmpty(p.getRequired())) {
            b.withRequiredDuringSchedulingIgnoredDuringExecution(p.getRequired().stream().map(this::toPodAffinityTerm).toList());
        }
        if (notEmpty(p.getPreferred())) {
            b.withPreferredDuringSchedulingIgnoredDuringExecution(p.getPreferred().stream()
                    .map(w -> new WeightedPodAffinityTermBuilder()
                            .withWeight(w.getWeight())
                            .withPodAffinityTerm(toPodAffinityTerm(w.getPodAffinityTerm()))
                            .build())
                    .toList());
        }

        return b.build();
    }

    private PodAffinityTerm toPodAffinityTerm(PodAffinityTermDTO t) {
        PodAffinityTermBuilder b = new PodAffinityTermBuilder();
        if (notEmpty(t.getNamespaces())) {
            b.withNamespaces(t.getNamespaces());
        }
        if (hasText(t.getTopologyKey())) {
            b.withTopologyKey(t.getTopologyKey());
        }
        if (t.getMatchLabels() != null && !t.getMatchLabels().isEmpty()) {
            b.withLabelSelector(new LabelSelectorBuilder().withMatchLabels(t.getMatchLabels()).build());
        }
        return b.build();
    }

    private Toleration toToleration(TolerationDTO t) {
        TolerationBuilder b = new TolerationBuilder();
        if (hasText(t.getKey())) {
            b.withKey(t.getKey());
        }
        if (hasText(t.getOperator())) {
            b.withOperator(t.getOperator());
        }
        if (t.getValue() != null) {
            b.withValue(t.getValue());
        }
        if (hasText(t.getEffect())) {
            b.withEffect(t.getEffect());
        }
        if (t.getTolerationSeconds() != null) {
            b.withTolerationSeconds(t.getTolerationSeconds());
        }
        return b.build();
    }

    /** 转换工作负载卷定义及对应的数据来源。 */
    private Volume toVolume(VolumeDTO v) {
        VolumeBuilder b = new VolumeBuilder().withName(v.getName());
        if (v.getEmptyDir() != null) {
            EmptyDirVolumeSourceBuilder e = new EmptyDirVolumeSourceBuilder();
            if (hasText(v.getEmptyDir().getMedium())) {
                e.withMedium(v.getEmptyDir().getMedium());
            }
            if (v.getEmptyDir().getSizeLimit() != null) {
                e.withSizeLimit(QuantityUtil.fromBase(v.getEmptyDir().getSizeLimit()));
            }
            b.withEmptyDir(e.build());
        } else if (v.getConfigMap() != null) {
            ConfigMapVolumeSourceBuilder c = new ConfigMapVolumeSourceBuilder().withName(v.getConfigMap().getName());
            if (notEmpty(v.getConfigMap().getItems())) {
                c.withItems(toKeyToPath(v.getConfigMap().getItems()));
            }
            b.withConfigMap(c.build());
        } else if (v.getSecret() != null) {
            SecretVolumeSourceBuilder s = new SecretVolumeSourceBuilder().withSecretName(v.getSecret().getSecretName());
            if (notEmpty(v.getSecret().getItems())) {
                s.withItems(toKeyToPath(v.getSecret().getItems()));
            }
            b.withSecret(s.build());
        } else if (v.getPersistentVolumeClaim() != null) {
            b.withPersistentVolumeClaim(new PersistentVolumeClaimVolumeSourceBuilder()
                    .withClaimName(v.getPersistentVolumeClaim().getClaimName())
                    .build());
        } else if (v.getHostPath() != null) {
            HostPathVolumeSourceBuilder h = new HostPathVolumeSourceBuilder().withPath(v.getHostPath().getPath());
            if (hasText(v.getHostPath().getType())) {
                h.withType(v.getHostPath().getType());
            }
            b.withHostPath(h.build());
        } else if (v.getProjected() != null) {
            // 将所有来源写到同一个卷中，保留卷默认权限和各文件单独设置的权限。
            b.withProjected(toProjected(v.getProjected()));
        } else if (v.getDownwardAPI() != null) {
            b.withDownwardAPI(toDownwardAPI(v.getDownwardAPI()));
        } else if (v.getCsi() != null) {
            b.withCsi(toCsi(v.getCsi()));
        } else if (v.getNfs() != null) {
            b.withNfs(toNfs(v.getNfs()));
        }
        return b.build();
    }

    private ProjectedVolumeSource toProjected(ProjectedVolumeDTO d) {
        ProjectedVolumeSourceBuilder b = new ProjectedVolumeSourceBuilder();
        if (d.getDefaultMode() != null) {
            b.withDefaultMode(d.getDefaultMode());
        }
        if (notEmpty(d.getSources())) {
            // 逐项按原顺序写回，多个 ConfigMap 或 Secret 来源不能合并。
            b.withSources(d.getSources().stream().map(this::toProjectedSource).toList());
        }
        return b.build();
    }

    /** 映射一个投影来源。保留既有模板的可选字段，来源互斥由写入入口校验。 */
    private VolumeProjection toProjectedSource(ProjectedSourceDTO source) {
        VolumeProjectionBuilder projection = new VolumeProjectionBuilder();
        ServiceAccountTokenProjectionDTO token = source.getServiceAccountToken();
        if (token != null) {
            // 旧模板仍需完整回读和转换，普通业务的令牌准入由执行面单独检查。
            ServiceAccountTokenProjectionBuilder builder = new ServiceAccountTokenProjectionBuilder();
            if (hasText(token.getAudience())) {
                builder.withAudience(token.getAudience());
            }
            if (token.getExpirationSeconds() != null) {
                builder.withExpirationSeconds(token.getExpirationSeconds());
            }
            if (hasText(token.getPath())) {
                builder.withPath(token.getPath());
            }
            projection.withServiceAccountToken(builder.build());
        }
        ConfigMapProjectionDTO configMap = source.getConfigMap();
        if (configMap != null) {
            ConfigMapProjectionBuilder builder = new ConfigMapProjectionBuilder();
            if (hasText(configMap.getName())) {
                builder.withName(configMap.getName());
            }
            if (configMap.getOptional() != null) {
                builder.withOptional(configMap.getOptional());
            }
            if (notEmpty(configMap.getItems())) {
                // 只映射指定的键、相对路径和权限，未指定 items 时由集群投影所有键。
                builder.withItems(toKeyToPath(configMap.getItems()));
            }
            projection.withConfigMap(builder.build());
        }
        SecretProjectionDTO secret = source.getSecret();
        if (secret != null) {
            SecretProjectionBuilder builder = new SecretProjectionBuilder();
            if (hasText(secret.getName())) {
                builder.withName(secret.getName());
            }
            if (secret.getOptional() != null) {
                builder.withOptional(secret.getOptional());
            }
            if (notEmpty(secret.getItems())) {
                // 这里只转换键与文件的映射，不读取 Secret 内容。
                builder.withItems(toKeyToPath(secret.getItems()));
            }
            projection.withSecret(builder.build());
        }
        DownwardAPIProjectionDTO downward = source.getDownwardAPI();
        if (downward != null) {
            DownwardAPIProjectionBuilder builder = new DownwardAPIProjectionBuilder();
            if (notEmpty(downward.getItems())) {
                // 沿用独立 Downward API 卷的文件转换，资源除数从基础单位写回 Quantity。
                builder.withItems(downward.getItems().stream().map(this::toDownwardAPIFile).toList());
            }
            projection.withDownwardAPI(builder.build());
        }
        if (source.getClusterTrustBundle() != null) {
            // 按对象名或签名者写入信任根选择条件及输出路径。
            projection.withClusterTrustBundle(toClusterTrustBundle(source.getClusterTrustBundle()));
        }
        if (source.getPodCertificate() != null) {
            // 证书申请参数和各输出文件独立写回，不能用其中一条路径推断其他路径。
            projection.withPodCertificate(toPodCertificate(source.getPodCertificate()));
        }
        return projection.build();
    }

    /** 保留按名称和按签名者两种信任根选择方式，以及显式的 optional=false。 */
    private ClusterTrustBundleProjection toClusterTrustBundle(ClusterTrustBundleProjectionDTO trust) {
        ClusterTrustBundleProjectionBuilder builder = new ClusterTrustBundleProjectionBuilder();
        if (hasText(trust.getName())) {
            builder.withName(trust.getName());
        }
        if (hasText(trust.getSignerName())) {
            builder.withSignerName(trust.getSignerName());
        }
        if (trust.getLabelSelector() != null) {
            // 只有设置过选择器才写字段。空对象匹配该签名者的全部信任根，省略则不匹配。
            builder.withLabelSelector(toLabelSelector(trust.getLabelSelector()));
        }
        if (trust.getOptional() != null) {
            builder.withOptional(trust.getOptional());
        }
        if (hasText(trust.getPath())) {
            builder.withPath(trust.getPath());
        }
        return builder.build();
    }

    /** 证书包、私钥和证书链可以分别指定文件，未填写的路径不参与写入。 */
    private PodCertificateProjection toPodCertificate(PodCertificateProjectionDTO certificate) {
        PodCertificateProjectionBuilder builder = new PodCertificateProjectionBuilder();
        if (hasText(certificate.getSignerName())) {
            builder.withSignerName(certificate.getSignerName());
        }
        if (hasText(certificate.getKeyType())) {
            builder.withKeyType(certificate.getKeyType());
        }
        if (hasText(certificate.getCredentialBundlePath())) {
            builder.withCredentialBundlePath(certificate.getCredentialBundlePath());
        }
        if (hasText(certificate.getKeyPath())) {
            builder.withKeyPath(certificate.getKeyPath());
        }
        if (hasText(certificate.getCertificateChainPath())) {
            builder.withCertificateChainPath(certificate.getCertificateChainPath());
        }
        if (certificate.getMaxExpirationSeconds() != null) {
            builder.withMaxExpirationSeconds(certificate.getMaxExpirationSeconds());
        }
        if (certificate.getUserAnnotations() != null && !certificate.getUserAnnotations().isEmpty()) {
            builder.withUserAnnotations(certificate.getUserAnnotations());
        }
        return builder.build();
    }

    /** 将显式设置的信任根选择器转成 Fabric8 对象，两个条件都未填时保留空对象。 */
    private LabelSelector toLabelSelector(LabelSelectorDTO d) {
        LabelSelectorBuilder b = new LabelSelectorBuilder();
        if (d.getMatchLabels() != null && !d.getMatchLabels().isEmpty()) {
            b.withMatchLabels(d.getMatchLabels());
        }
        if (notEmpty(d.getMatchExpressions())) {
            // 按原顺序保留表达式的键、运算符和值列表。
            b.withMatchExpressions(d.getMatchExpressions().stream().map(r -> new LabelSelectorRequirementBuilder()
                    .withKey(r.getKey())
                    .withOperator(r.getOperator())
                    .withValues(r.getValues())
                    .build()).toList());
        }
        return b.build();
    }

    private DownwardAPIVolumeSource toDownwardAPI(DownwardAPIVolumeDTO d) {
        DownwardAPIVolumeSourceBuilder b = new DownwardAPIVolumeSourceBuilder();
        if (d.getDefaultMode() != null) {
            b.withDefaultMode(d.getDefaultMode());
        }
        if (notEmpty(d.getItems())) {
            b.withItems(d.getItems().stream().map(this::toDownwardAPIFile).toList());
        }
        return b.build();
    }

    /** 描述需要投射到文件的资源字段。 */
    private DownwardAPIVolumeFile toDownwardAPIFile(DownwardAPIVolumeFileDTO d) {
        DownwardAPIVolumeFileBuilder b = new DownwardAPIVolumeFileBuilder();
        if (hasText(d.getPath())) {
            b.withPath(d.getPath());
        }
        if (d.getMode() != null) {
            b.withMode(d.getMode());
        }
        if (d.getFieldRef() != null) {
            ObjectFieldSelectorBuilder f = new ObjectFieldSelectorBuilder();
            if (hasText(d.getFieldRef().getApiVersion())) {
                f.withApiVersion(d.getFieldRef().getApiVersion());
            }
            if (hasText(d.getFieldRef().getFieldPath())) {
                f.withFieldPath(d.getFieldRef().getFieldPath());
            }
            b.withFieldRef(f.build());
        }
        if (d.getResourceFieldRef() != null) {
            ResourceFieldSelectorBuilder r = new ResourceFieldSelectorBuilder();
            if (hasText(d.getResourceFieldRef().getContainerName())) {
                r.withContainerName(d.getResourceFieldRef().getContainerName());
            }
            if (d.getResourceFieldRef().getDivisor() != null) {
                r.withDivisor(QuantityUtil.fromBase(d.getResourceFieldRef().getDivisor()));
            }
            if (hasText(d.getResourceFieldRef().getResource())) {
                r.withResource(d.getResourceFieldRef().getResource());
            }
            b.withResourceFieldRef(r.build());
        }
        return b.build();
    }

    private CSIVolumeSource toCsi(CsiVolumeDTO d) {
        CSIVolumeSourceBuilder b = new CSIVolumeSourceBuilder();
        if (hasText(d.getDriver())) {
            b.withDriver(d.getDriver());
        }
        if (d.getReadOnly() != null) {
            b.withReadOnly(d.getReadOnly());
        }
        if (hasText(d.getFsType())) {
            b.withFsType(d.getFsType());
        }
        if (d.getVolumeAttributes() != null && !d.getVolumeAttributes().isEmpty()) {
            b.withVolumeAttributes(d.getVolumeAttributes());
        }
        if (d.getNodePublishSecretRef() != null && hasText(d.getNodePublishSecretRef().getName())) {
            b.withNodePublishSecretRef(new LocalObjectReferenceBuilder().withName(d.getNodePublishSecretRef().getName()).build());
        }
        return b.build();
    }

    private NFSVolumeSource toNfs(NfsVolumeDTO d) {
        NFSVolumeSourceBuilder b = new NFSVolumeSourceBuilder();
        if (hasText(d.getServer())) {
            b.withServer(d.getServer());
        }
        if (hasText(d.getPath())) {
            b.withPath(d.getPath());
        }
        if (d.getReadOnly() != null) {
            b.withReadOnly(d.getReadOnly());
        }
        return b.build();
    }

    private List<KeyToPath> toKeyToPath(List<KeyToPathDTO> items) {
        return items.stream().map(i -> new KeyToPathBuilder()
                        .withKey(i.getKey())
                        .withPath(i.getPath())
                        .withMode(i.getMode()).build())
                .toList();
    }

    /** 在资源转换中将 StrategyDTO 映射为 DeploymentStrategy，输入为 null 时返回 null。 */
    private DeploymentStrategy toDeploymentStrategy(StrategyDTO s) {
        if (s == null) {
            return null;
        }
        DeploymentStrategyBuilder b = new DeploymentStrategyBuilder();
        if (hasText(s.getType())) {
            b.withType(s.getType());
        }
        RollingUpdateDTO ru = s.getRollingUpdate();
        if (ru != null && (hasText(ru.getMaxSurge()) || hasText(ru.getMaxUnavailable()))) {
            RollingUpdateDeploymentBuilder r = new RollingUpdateDeploymentBuilder();
            if (hasText(ru.getMaxSurge())) {
                r.withMaxSurge(toIntOrString(ru.getMaxSurge()));
            }
            if (hasText(ru.getMaxUnavailable())) {
                r.withMaxUnavailable(toIntOrString(ru.getMaxUnavailable()));
            }
            b.withRollingUpdate(r.build());
        }
        return b.build();
    }

    /** 在资源转换中将 StrategyDTO 映射为 StatefulSetUpdateStrategy，输入为 null 时返回 null。 */
    private StatefulSetUpdateStrategy toStatefulSetUpdateStrategy(StrategyDTO s) {
        if (s == null) {
            return null;
        }
        StatefulSetUpdateStrategyBuilder b = new StatefulSetUpdateStrategyBuilder();
        if (hasText(s.getType())) {
            b.withType(s.getType());
        }
        RollingUpdateDTO ru = s.getRollingUpdate();
        if (ru != null && (ru.getPartition() != null || hasText(ru.getMaxUnavailable()))) {
            RollingUpdateStatefulSetStrategyBuilder r = new RollingUpdateStatefulSetStrategyBuilder();
            if (hasText(ru.getMaxUnavailable())) {
                r.withMaxUnavailable(toIntOrString(ru.getMaxUnavailable()));
            }
            if (ru.getPartition() != null) {
                r.withPartition(ru.getPartition());
            }
            b.withRollingUpdate(r.build());
        }
        return b.build();
    }

    /** 在资源转换中将 StrategyDTO 映射为 DaemonSetUpdateStrategy，输入为 null 时返回 null。 */
    private DaemonSetUpdateStrategy toDaemonSetUpdateStrategy(StrategyDTO s) {
        if (s == null) {
            return null;
        }
        DaemonSetUpdateStrategyBuilder b = new DaemonSetUpdateStrategyBuilder();
        if (hasText(s.getType())) {
            b.withType(s.getType());
        }
        RollingUpdateDTO ru = s.getRollingUpdate();
        if (ru != null && hasText(ru.getMaxUnavailable())) {
            b.withRollingUpdate(new RollingUpdateDaemonSetBuilder()
                    .withMaxUnavailable(toIntOrString(ru.getMaxUnavailable()))
                    .build());
        }
        return b.build();
    }

    private List<PersistentVolumeClaim> toPvcTemplates(List<PvcTemplateDTO> list) {
        if (list == null || list.isEmpty()) {
            return null;
        }
        return list.stream().map(t -> {
            // storage 缺省时不挂 resources（Map.of 不容忍 null 值）
            VolumeResourceRequirements res = t.getStorage() != null
                    ? new VolumeResourceRequirementsBuilder()
                    .withRequests(Map.of("storage", QuantityUtil.fromBase(t.getStorage()))).build()
                    : null;
            return new PersistentVolumeClaimBuilder()
                    .withNewMetadata().withName(t.getName()).endMetadata()
                    .withNewSpec()
                    .withAccessModes(t.getAccessModes())
                    .withStorageClassName(t.getStorageClassName())
                    .withVolumeMode(t.getVolumeMode())
                    .withResources(res)
                    .endSpec().build();
        }).toList();
    }

    private StatefulSetPersistentVolumeClaimRetentionPolicy toPvcRetentionPolicy(PersistentVolumeClaimRetentionPolicyDTO in) {
        if (in == null) {
            return null;
        }
        return new StatefulSetPersistentVolumeClaimRetentionPolicy(in.getWhenDeleted(), in.getWhenScaled());
    }

    private StatefulSetOrdinals toOrdinals(OrdinalsDTO in) {
        if (in == null || in.getStart() == null) {
            return null;
        }
        return new StatefulSetOrdinals(in.getStart());
    }

    // ==================== selector/labels 约定（适配器正确性，非业务） ====================

    /**
     * spec.selector.matchLabels → DTO（null 安全），供前端反查该工作负载的 Pod
     */
    private static Map<String, String> matchLabels(LabelSelector ls) {
        return ls != null ? ls.getMatchLabels() : null;
    }

    /**
     * selector 固定 app=name，保证是模板标签的子集
     */
    private Map<String, String> selectorLabels(WorkloadDTO dto) {
        return Map.of("app", dto.getName());
    }

    /**
     * 模板标签 = 用户标签 + app=name（覆盖同名键，保证 selector 可匹配）
     */
    private Map<String, String> effectiveLabels(WorkloadDTO dto) {
        Map<String, String> labels = new LinkedHashMap<>();
        if (dto.getLabels() != null) {
            labels.putAll(dto.getLabels());
        }
        labels.put("app", dto.getName());
        return labels;
    }

    /**
     * description → metadata.annotations["description"]（spec D6）；无描述时返回 null 不写空块
     */
    private Map<String, String> effectiveAnnotations(WorkloadDTO dto) {
        if (!hasText(dto.getDescription())) {
            return null;
        }
        Map<String, String> annotations = new LinkedHashMap<>();
        annotations.put("description", dto.getDescription());
        return annotations;
    }

    // ==================== 判空工具 ====================

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /**
     * 方向相反的条件：**status=True 才是出问题**。Deployment 的 {@code ReplicaFailure} 就是这一类
     * （控制器建不出 Pod 时被置 True）。把它的 True 当成"健康"跳过，用户看到的就是"镜像改了、Pod 没重建，
     * 平台一句话都不说"——2026-10-26 实报：新 Pod 被命名空间配额拒（exceeded quota: limits.memory）。
     */
    private static final Set<String> NEGATIVE_WHEN_TRUE = Set.of("ReplicaFailure");

    /**
     * 汇总工作负载「为什么不成功」：status.conditions 中异常的条件（如 Progressing=False / Available=False，
     * 以及 {@link #NEGATIVE_WHEN_TRUE} 里 True 才算异常的类型），
     * 逐条拼成 "Type reason: message"。没有异常时返回 null → 前端不显示悬浮提示。
     * 三种 kind 的条件类型不同但访问器一致，故用泛型 + 方法引用复用。
     */
    private static <T> String conditionsReason(List<T> conds,
                                               Function<T, String> type, Function<T, String> status,
                                               Function<T, String> reason, Function<T, String> message) {
        List<String> lines = new ArrayList<>();
        if (conds == null) {
            return null;
        }
        for (T c : conds) {
            String conditionType = type.apply(c);
            if ("True".equals(status.apply(c)) && !NEGATIVE_WHEN_TRUE.contains(conditionType)) {
                continue;
            }
            String line = condLine(conditionType, reason.apply(c), message.apply(c));
            if (line != null) {
                lines.add(line);
            }
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    /**
     * 条件行：Type reason: message（缺哪段省哪段，全空返回 null）
     */
    private static String condLine(String type, String reason, String message) {
        StringBuilder sb = new StringBuilder();
        if (hasText(type)) {
            sb.append(type);
        }
        if (hasText(reason)) {
            if (!sb.isEmpty()) {
                sb.append(' ');
            }
            sb.append(reason);
        }
        if (hasText(message)) {
            if (!sb.isEmpty()) {
                sb.append(": ");
            }
            sb.append(message);
        }
        return sb.isEmpty() ? null : sb.toString();
    }

    /**
     * DTO 里的 IntOrString 以字符串承载。纯整数必须序列化为 JSON number（K8s 端口/副本数按数值校验），
     * 否则按 string（命名端口如 "http"、百分比如 "25%"）。用 String 构造器会把 "8080" 变成字符串，被 API server 当命名端口拒绝。
     */
    private static IntOrString toIntOrString(String value) {
        if (value == null) {
            return null;
        }
        String s = value.trim();
        if (s.matches("-?\\d+")) {
            try {
                return new IntOrString(Integer.parseInt(s));
            } catch (NumberFormatException ignored) { /* 超出 int 范围，退回 string */ }
        }
        return new IntOrString(s);
    }

    private static boolean notEmpty(Collection<?> c) {
        return c != null && !c.isEmpty();
    }

}
