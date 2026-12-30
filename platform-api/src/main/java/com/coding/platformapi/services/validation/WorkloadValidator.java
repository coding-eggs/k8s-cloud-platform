package com.coding.platformapi.services.validation;

import com.coding.common.security.BusinessResourcePolicy;
import com.coding.common.security.RestrictedResourceAccess;
import lombok.RequiredArgsConstructor;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.*;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/**工作负载业务校验（§5 硬约束，kind 感知）。失败抛 CloudPlatformException(中文)，不打到 k8s-server */
@Component
@RequiredArgsConstructor
public class WorkloadValidator {
    private final RestrictedResourceAccess access;

    private static final String KIND_DEPLOYMENT = "deployment";
    private static final String KIND_STATEFULSET = "statefulset";
    private static final String KIND_DAEMONSET = "daemonset";
    private static final Set<String> VALID_KINDS = Set.of(KIND_DEPLOYMENT, KIND_STATEFULSET, KIND_DAEMONSET);

    /** 在写入前校验工作负载配置。 */
    public void validate(WorkloadDTO dto) {
        if (dto == null) {
            throw err("工作负载不能为空");
        }
        String kind = dto.getKind() != null ? dto.getKind().trim().toLowerCase() : "";
        if (!VALID_KINDS.contains(kind)) {
            throw err("不支持的工作负载类型: " + dto.getKind());
        }
        PodSpecDTO spec = podSpecOf(dto);
        List<VolumeDTO> volumes = spec.getVolumes() == null ? List.of() : spec.getVolumes();
        BooleanSupplier canManage = BusinessResourcePolicy.forOperation(access);
        for (VolumeDTO volume : volumes) {
            if (volume == null) {
                throw err("卷定义不能为空");
            }
            // 先检查声明类型和实际受限子对象，不能通过修改 type 绕过原有权限限制。
            BusinessResourcePolicy.checkVolume(volume.getName(), volume.getType(), canManage);
            if (volume.getHostPath() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "hostPath", canManage);
            }
            if (volume.getNfs() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "nfs", canManage);
            }
            if (volume.getCsi() != null) {
                BusinessResourcePolicy.checkVolume(volume.getName(), "csi", canManage);
            }
            // 创建与完整更新都在下发前检查投影来源、同卷路径和文件权限。
            ProjectedVolumeValidator.validate(volume);
        }

        // 先检查探针、生命周期等互斥条件，并清除当前更新策略不适用的字段。
        validateA(spec, kind, dto);   // A 互斥/条件（含忽略类字段就地置 null）
        // 在整理后的配置上校验探针阈值、滚动更新参数和资源数量等取值。
        validateB(spec, kind, dto);   // B 取值约束（含 B4 严格 quantity）
        // 最后检查名称唯一性和引用关系，避免配置引用未声明的资源。
        validateC(spec, kind, dto);   // C 唯一性/引用完整性
    }

    private PodSpecDTO podSpecOf(WorkloadDTO dto) {
        if (dto.getPodTemplate() == null || dto.getPodTemplate().getSpec() == null) {
            throw err("缺少 Pod 模板（至少需要一个容器）");
        }
        return dto.getPodTemplate().getSpec();
    }

    // ---------- A 互斥 / 条件字段 ----------
    private void validateA(PodSpecDTO spec, String kind, WorkloadDTO dto) {
        // 普通 init 容器不能配置生命周期或探针。restartable init sidecar 与主容器共用探针规则。
        for (ContainerDTO c : initContainers(spec)) {
            if ("Always".equals(c.getRestartPolicy())) {
                continue;
            }
            String ctx = "初始化容器「" + c.getName() + "」";
            if (c.getLifecycle() != null || c.getLivenessProbe() != null
                    || c.getReadinessProbe() != null || c.getStartupProbe() != null) {
                throw err(ctx + " 不允许配置生命周期或探针");
            }
        }
        // A2/A3 主容器与 restartable init sidecar。
        for (ContainerDTO c : allContainers(spec)) {
            String ctx = "容器「" + c.getName() + "」";
            // 三类探针分别校验，未配置的探针跳过，已配置的只能选择一种探测方式。
            checkExactlyOneHandler(c.getLivenessProbe(), ctx + " livenessProbe");
            checkExactlyOneHandler(c.getReadinessProbe(), ctx + " readinessProbe");
            checkExactlyOneHandler(c.getStartupProbe(), ctx + " startupProbe");
            if (c.getLifecycle() != null) {
                checkExactlyOneHook(c.getLifecycle().getPostStart(), ctx + " postStart");
                checkExactlyOneHook(c.getLifecycle().getPreStop(), ctx + " preStop");
            }
        }
        // A4 strategy 非滚动更新时丢弃 rollingUpdate；A5 daemonset 丢弃 maxSurge
        StrategyDTO st = dto.getStrategy();
        if (st != null && st.getRollingUpdate() != null) {
            boolean nonRolling = "Recreate".equals(st.getType()) || "OnDelete".equals(st.getType());
            if (nonRolling) { st.setRollingUpdate(null); return; }
            if (KIND_DAEMONSET.equals(kind)) {
                st.getRollingUpdate().setMaxSurge(null);
            }
        }
        // A6 固定 IP（Calico ipAddrs）：仅单副本 deployment/statefulset；replicas 未填按 K8s 默认 1
        List<String> staticIps = dto.getPodTemplate() != null ? dto.getPodTemplate().getStaticIps() : null;
        if (staticIps != null && !staticIps.isEmpty()) {
            boolean kindOk = KIND_DEPLOYMENT.equals(kind) || KIND_STATEFULSET.equals(kind);
            int replicas = dto.getReplicas() != null ? dto.getReplicas() : 1;
            if (!kindOk || replicas != 1) {
                throw err("固定 IP（staticIps）仅支持单副本（replicas=1）的 Deployment/StatefulSet");
            }
        }
    }

    private void checkExactlyOneHandler(ProbeDTO p, String ctx) {
        if (p == null) {
            return;
        }
        int n = (p.getHttpGet() != null ? 1 : 0) + (p.getTcpSocket() != null ? 1 : 0) + (p.getExec() != null ? 1 : 0);
        if (n != 1) {
            throw err(ctx + " 必须且只能配置一种探测方式（httpGet/tcpSocket/exec）");
        }
    }

    private void checkExactlyOneHook(HandlerDTO h, String ctx) {
        if (h == null) {
            return;
        }
        int n = (h.getExec() != null ? 1 : 0) + (h.getHttpGet() != null ? 1 : 0) + (h.getSleep() != null ? 1 : 0);
        if (n != 1) {
            throw err(ctx + " 必须且只能配置一种动作（exec/httpGet/sleep）");
        }
    }

    // ---------- B 取值约束 ----------
    private void validateB(PodSpecDTO spec, String kind, WorkloadDTO dto) {
        // B2/B3 探针取值约束。
        for (ContainerDTO c : allContainers(spec)) {
            String ctx = "容器「" + c.getName() + "」";
            if (c.getLivenessProbe() != null && c.getLivenessProbe().getSuccessThreshold() != null
                    && c.getLivenessProbe().getSuccessThreshold() != 1) {
                throw err(ctx + " livenessProbe.successThreshold 必须为 1");
            }
            if (c.getStartupProbe() != null && c.getStartupProbe().getSuccessThreshold() != null
                    && c.getStartupProbe().getSuccessThreshold() != 1) {
                throw err(ctx + " startupProbe.successThreshold 必须为 1");
            }
            for (Map.Entry<String, ProbeDTO> e : probeEntries(c).entrySet()) {
                ProbeDTO p = e.getValue();
                if (p == null) {
                    continue;
                }
                if (p.getPeriodSeconds() != null && p.getPeriodSeconds() < 1) {
                    throw err(ctx + " " + e.getKey() + ".periodSeconds 最小为 1");
                }
                if (p.getTimeoutSeconds() != null && p.getTimeoutSeconds() < 1) {
                    throw err(ctx + " " + e.getKey() + ".timeoutSeconds 最小为 1");
                }
            }
        }
        // B4 resources requests ≤ limits —— 所有容器（init+main）
        for (ContainerDTO c : allContainers(spec)) {
            checkResources("容器「" + c.getName() + "」", c.getResources());
        }
        // B5 deployment maxSurge 与 maxUnavailable 不能同时为 0
        if (KIND_DEPLOYMENT.equals(kind) && dto.getStrategy() != null && "RollingUpdate".equals(dto.getStrategy().getType())) {
            RollingUpdateDTO ru = dto.getStrategy().getRollingUpdate();
            if (ru != null && isZero(ru.getMaxSurge()) && isZero(ru.getMaxUnavailable())) {
                throw err("Deployment 滚动更新 maxSurge 与 maxUnavailable 不能同时为 0");
            }
        }
        // B6/B7 toleration
        if (spec.getTolerations() != null) {
            for (TolerationDTO t : spec.getTolerations()) {
                boolean keyBlank = !StringUtils.hasText(t.getKey());
                String op = StringUtils.hasText(t.getOperator()) ? t.getOperator() : "Equal";
                if (keyBlank && !"Exists".equals(op)) {
                    throw err("toleration 未填 key 时 operator 必须为 Exists");
                }
                if ("Exists".equals(op) && StringUtils.hasText(t.getValue())) {
                    throw err("toleration operator=Exists 时不能填 value");
                }
                if (!"Exists".equals(op) && !StringUtils.hasText(t.getValue())) {
                    throw err("toleration operator=" + op + " 时 value 必填");
                }
                // B7 tolerationSeconds 仅 NoExecute 有效，否则丢弃
                if (t.getTolerationSeconds() != null && !"NoExecute".equals(t.getEffect())) {
                    t.setTolerationSeconds(null);
                }
            }
        }
    }

    /** 校验工作负载中的资源请求和限制。 */
    private void checkResources(String ctx, ResourcesDTO r) {
        if (r == null) {
            return;
        }
        // 合并两侧的资源名再校验，避免漏掉只在 requests 或 limits 一侧声明的 GPU 资源。
        Set<String> keys = new HashSet<>();
        if (r.getRequests() != null) {
            keys.addAll(r.getRequests().keySet());
        }
        if (r.getLimits() != null) {
            keys.addAll(r.getLimits().keySet());
        }
        for (String key : keys) {
            if (key.startsWith("nvidia.com/")) {
                throw err(ctx + " 请选择已获批的 DRA 整卡规格");
            }
            if (!key.startsWith(GpuNamespaceQuota.RESOURCE_PREFIX)) {
                continue;
            }
            boolean hasRequest = r.getRequests() != null && r.getRequests().containsKey(key);
            boolean hasLimit = r.getLimits() != null && r.getLimits().containsKey(key);
            BigDecimal limit = hasLimit ? r.getLimits().get(key) : null;
            BigDecimal request = hasRequest ? r.getRequests().get(key) : null;
            // 数量上限必须是可表示的正整数，显式请求量必须与上限相同。
            if (limit == null || limit.signum() <= 0 || limit.stripTrailingZeros().scale() > 0
                    || limit.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE)) > 0
                    || hasRequest && (request == null || request.compareTo(limit) != 0)) {
                throw err(ctx + " 资源「" + key + "」的 limit 必须为正整数，显式 request 必须等于 limit");
            }
        }
        if (r.getRequests() == null || r.getRequests().isEmpty()) {
            return;
        }
        Map<String, BigDecimal> lim = r.getLimits();
        for (Map.Entry<String, BigDecimal> e : r.getRequests().entrySet()) {
            BigDecimal limit = lim != null ? lim.get(e.getKey()) : null;
            if (e.getValue() == null || limit == null) {
                continue; // 仅两者都有才比较
            }
            if (e.getValue().compareTo(limit) > 0) {
                throw err(ctx + " 资源「" + e.getKey() + "」的 requests(" + e.getValue()
                        + ") 不能大于 limits(" + limit + ")");
            }
        }
    }

    // ---------- C 唯一性 / 引用完整性 ----------
    private void validateC(PodSpecDTO spec, String kind, WorkloadDTO dto) {
        List<ContainerDTO> main = spec.getContainers() != null ? spec.getContainers() : List.of();
        List<ContainerDTO> init = spec.getInitContainers() != null ? spec.getInitContainers() : List.of();

        // C1 至少一个容器
        if (main.isEmpty()) {
            throw err("至少需要一个容器");
        }

        // C2 所有容器名（init+普通）全局唯一 + DNS_LABEL
        Set<String> seen = new HashSet<>();
        for (ContainerDTO c : main) {
            checkName(c, "容器", seen);
        }
        for (ContainerDTO c : init) {
            checkName(c, "初始化容器", seen);
        }

        // C3 volumeMounts[].name 必须引用已定义 volumes[].name
        Set<String> volNames = new HashSet<>();
        if (spec.getVolumes() != null) {
            for (VolumeDTO v : spec.getVolumes()) {
                if (v.getName() != null) {
                    volNames.add(v.getName());
                }
            }
        }
        // R12: STS volumeClaimTemplate 名称也是合法挂载引用（K8s 控制器注入，不能同时进 spec.volumes）
        if (KIND_STATEFULSET.equals(kind) && dto.getVolumeClaimTemplates() != null) {
            for (PvcTemplateDTO t : dto.getVolumeClaimTemplates()) {
                if (t.getName() != null) {
                    volNames.add(t.getName());
                }
            }
        }
        for (ContainerDTO c : allContainers(spec)) {
            if (c.getVolumeMounts() == null) {
                continue;
            }
            for (VolumeMountDTO m : c.getVolumeMounts()) {
                if (!StringUtils.hasText(m.getName())) {
                    throw err("容器「" + c.getName() + "」存在未命名卷挂载");
                }
                if (!volNames.contains(m.getName())) {
                    throw err("容器「" + c.getName() + "」挂载的卷「" + m.getName() + "」未在 volumes 中定义");
                }
            }
        }

        // C4 STS：每个 volumeClaimTemplate.name 必须被至少一个容器的 volumeMount 同名引用
        if (KIND_STATEFULSET.equals(kind) && dto.getVolumeClaimTemplates() != null) {
            Set<String> mounted = new HashSet<>();
            for (ContainerDTO c : allContainers(spec)) {
                if (c.getVolumeMounts() == null) {
                    continue;
                }
                for (VolumeMountDTO m : c.getVolumeMounts()) {
                    if (m.getName() != null) {
                        mounted.add(m.getName());
                    }
                }
            }
            for (PvcTemplateDTO t : dto.getVolumeClaimTemplates()) {
                if (!mounted.contains(t.getName())) {
                    throw err("volumeClaimTemplate「" + t.getName() + "」需至少一个容器以同名 volumeMount 引用");
                }
            }
        }
    }

    private void checkName(ContainerDTO c, String label, Set<String> seen) {
        String n = c.getName();
        if (!StringUtils.hasText(n)) {
            throw err(label + " 名称不能为空");
        }
        if (!n.matches("^[a-z0-9]([-a-z0-9]*[a-z0-9])?$")) {
            throw err(label + " 名称「" + n + "」需符合 DNS_LABEL（小写字母/数字/-，字母或数字开头结尾）");
        }
        if (!seen.add(n)) {
            throw err("容器名重复：「" + n + "」（所有容器名须全局唯一）");
        }
    }

    // ---------- 工具 ----------
    private List<ContainerDTO> mainContainers(PodSpecDTO spec) {
        return spec.getContainers() != null ? spec.getContainers() : List.of();
    }

    private List<ContainerDTO> initContainers(PodSpecDTO spec) {
        return spec.getInitContainers() != null ? spec.getInitContainers() : List.of();
    }

    /**init + main，供 B4(resources) 与 C 规则使用*/
    private List<ContainerDTO> allContainers(PodSpecDTO spec) {
        List<ContainerDTO> all = new ArrayList<>();
        all.addAll(initContainers(spec));
        all.addAll(mainContainers(spec));
        return all;
    }

    private Map<String, ProbeDTO> probeEntries(ContainerDTO c) {
        Map<String, ProbeDTO> m = new LinkedHashMap<>();
        m.put("livenessProbe", c.getLivenessProbe());
        m.put("readinessProbe", c.getReadinessProbe());
        m.put("startupProbe", c.getStartupProbe());
        return m;
    }

    /**maxSurge/maxUnavailable 是 IntOrString（整数或百分比如 "25%"），非 Quantity；判断是否为 0*/
    private boolean isZero(String intOrString) {
        if (!StringUtils.hasText(intOrString)) {
            return false; // 未填不算 0（K8s 有默认值）
        }
        String s = intOrString.trim();
        try {
            if (s.endsWith("%")) {
                return new BigDecimal(s.substring(0, s.length() - 1)).signum() == 0;
            }
            return new BigDecimal(s).signum() == 0;
        } catch (NumberFormatException e) {
            throw err("无法解析 maxSurge/maxUnavailable: " + intOrString);
        }
    }

    private CloudPlatformException err(String msg) {
        return new CloudPlatformException(EnumResponseType.ERROR, msg);
    }
}
