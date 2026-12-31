package com.coding.k8score.converter.impl.core;

import com.coding.k8score.converter.MetaUtil;

import com.coding.common.models.k8s.dto.*;
import com.coding.k8score.converter.CommonConverter;
import com.coding.k8score.util.QuantityUtil;
import io.fabric8.kubernetes.api.model.*;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Pod ⇄ PodDTO（只读：列表/查询返回；Pod 不支持平台侧创建/更新）。
 * revert 额外产出 {@code containerDetails}：把 spec 容器定义与 status 运行态按名合并，供详情页展示。
 */
public class CoreV1PodConverter implements CommonConverter<Pod, PodDTO> {

    /**
     * Pod 不支持平台侧创建。
     *
     * @param in 待转换的资源描述
     * @throws UnsupportedOperationException 当前转换方向不受支持
     */
    @Override
    public Pod convert(PodDTO in) {
        throw new UnsupportedOperationException("Pod 不支持平台侧创建");
    }

    /**
     * 将 Pod 转换为 平台资源视图。
     *
     * @param pod 集群返回的资源对象
     * @return 转换后的 PodDTO，输入为空时返回 null
     */
    @Override
    public PodDTO revert(Pod pod) {
        if (pod == null) {
            return null;
        }
        PodDTO dto = new PodDTO();
        if (pod.getMetadata() != null) {
            dto.setUid(pod.getMetadata().getUid());
            dto.setName(pod.getMetadata().getName());
            dto.setNamespace(pod.getMetadata().getNamespace());
            dto.setLabels(pod.getMetadata().getLabels());
            dto.setOwnerReferences(MetaUtil.ownerRefs(pod.getMetadata()));
            if (pod.getMetadata().getAnnotations() != null && !pod.getMetadata().getAnnotations().isEmpty()) {
                Map<String, Object> ann = new HashMap<>(pod.getMetadata().getAnnotations());
                dto.setAnnotations(ann);
            }
            if (pod.getMetadata().getCreationTimestamp() != null) {
                dto.setCreationTime(pod.getMetadata().getCreationTimestamp());
            }
        }
        PodSpec spec = pod.getSpec();
        dto.setNodeName(spec.getNodeName());
        dto.setServiceAccountName(spec.getServiceAccountName());

        // 普通容器和初始化容器分开按名称匹配，以规格顺序展示，状态缺失时仍保留定义。
        PodStatus status = pod.getStatus();
        List<PodContainerDTO> details = new ArrayList<>();
        if (spec.getContainers() != null) {
            dto.setContainers(spec.getContainers().stream().map(Container::getName).toList());
        }
        // 列表中的容器名只来自普通容器，详情还需在末尾追加初始化容器。
        addDetails(details, spec.getContainers(), status == null ? null : status.getContainerStatuses(), false);
        addDetails(details, spec.getInitContainers(), status == null ? null : status.getInitContainerStatuses(), true);
        dto.setContainerDetails(details);

        if (status != null) {
            dto.setPhase(status.getPhase());
            dto.setPodIp(status.getPodIP());
            dto.setHostIp(status.getHostIP());
            int restarts = 0;
            for (PodContainerDTO d : details) {
                restarts += (d.getRestartCount() != null ? d.getRestartCount() : 0);
            }
            dto.setRestarts(restarts);
            dto.setStatusReason(buildStatusReason(status.getConditions(), details));
        }
        return dto;
    }

    /** 同名状态沿用最后一条，缺少状态的容器仅转换规格。 */
    private void addDetails(List<PodContainerDTO> details, List<Container> containers,
                            List<ContainerStatus> statuses, boolean init) {
        if (containers == null) {
            return;
        }
        Map<String, ContainerStatus> byName = new HashMap<>();
        if (statuses != null) {
            for (ContainerStatus status : statuses) {
                byName.put(status.getName(), status);
            }
        }
        for (Container container : containers) {
            details.add(toDetail(container, byName.get(container.getName()), init));
        }
    }

    /**
     * 汇总 Pod「为什么不成功」：非 True 的 pod 条件（调度/就绪）+ 非 Running 容器的 reason/message。
     * 健康时（条件全 True、容器全 Running）返回 null → 前端不显示悬浮提示。
     */
    private String buildStatusReason(List<PodCondition> conditions, List<PodContainerDTO> details) {
        List<String> lines = new ArrayList<>();
        // 只有已显示的条件才参与去重，保留相同原因和消息的首条有效条件。
        Set<String> displayed = new HashSet<>();
        for (PodCondition c : conditions == null ? List.<PodCondition>of() : conditions) {
            if ("True".equals(c.getStatus()) || displayed.contains(c.getReason() + c.getMessage())) {
                continue;
            }
            String line = condLine(c.getType(), c.getReason(), c.getMessage());
            if (line != null) {
                lines.add(line);
                displayed.add(c.getReason() + c.getMessage());
            }
        }
        for (PodContainerDTO d : details) {
            if ("Running".equals(d.getState()) || "Completed".equals(d.getReason())) {
                continue;
            }
            StringBuilder sb = new StringBuilder();
            if (hasText(d.getName())) {
                sb.append('[').append(d.getName()).append("] ");
            }
            sb.append(d.getReason());
            if (hasText(d.getMessage())) {
                sb.append(": ").append(d.getMessage());
            }
            lines.add(sb.toString());
        }
        return lines.isEmpty() ? null : String.join("\n", lines);
    }

    /** 条件行：Type reason: message（缺哪段省哪段，全空返回 null） */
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

    private static boolean hasText(String s) {
        return s != null && !s.trim().isEmpty();
    }

    // ==================== spec + status → PodContainerDTO ====================

    private PodContainerDTO toDetail(Container c, ContainerStatus st, boolean init) {
        PodContainerDTO d = new PodContainerDTO();
        d.setName(c.getName());
        d.setImage(c.getImage());
        d.setCommand(c.getCommand());
        d.setArgs(c.getArgs());
        d.setWorkingDir(c.getWorkingDir());
        d.setImagePullPolicy(c.getImagePullPolicy());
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

        d.setInit(init);
        if (st == null) {
            return d;
        }
        d.setReady(st.getReady());
        d.setRestartCount(st.getRestartCount() != null ? st.getRestartCount() : 0);
        ContainerState state = st.getState();
        if (state == null) {
            return d;
        }
        if (state.getRunning() != null) {
            d.setState("Running");
            d.setStartedAt(state.getRunning().getStartedAt());
        } else if (state.getWaiting() != null) {
            d.setState("Waiting");
            d.setReason(state.getWaiting().getReason());
            d.setMessage(state.getWaiting().getMessage());
        } else if (state.getTerminated() != null) {
            d.setState("Terminated");
            d.setReason(state.getTerminated().getReason());
            d.setMessage(state.getTerminated().getMessage());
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

    /** 转换环境变量引用的外部数据来源。 */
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

        if (v.getFileKeyRef() != null) {
            FileKeySelectorDTO x = new FileKeySelectorDTO();
            x.setKey(v.getFileKeyRef().getKey());
            x.setOptional(v.getFileKeyRef().getOptional());
            x.setPath(v.getFileKeyRef().getPath());
            x.setVolumeName(v.getFileKeyRef().getVolumeName());
            d.setFileKeyRef(x);
        }

        if (v.getResourceFieldRef() != null) {
            ResourceFieldSelectorDTO x = new ResourceFieldSelectorDTO();
            x.setContainerName(v.getResourceFieldRef().getContainerName());
            x.setResource(v.getResourceFieldRef().getResource());
            x.setDivisor(QuantityUtil.toBase(v.getResourceFieldRef().getDivisor()));
            d.setResourceFieldRef(x);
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

    private Map<String, BigDecimal> fromQuantities(Map<String, Quantity> m) {
        return QuantityUtil.toBaseMap(m);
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
            x.setPort(p.getHttpGet().getPort() != null ? p.getHttpGet().getPort().getIntVal(): null);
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

}
