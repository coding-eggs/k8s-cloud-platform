package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.services.GpuComponent;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import tools.jackson.databind.json.JsonMapper;

import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.install.InstallSupport.joinNotes;
import static com.coding.platformapi.components.install.InstallSupport.truncate;

/** 区分外部 GPU 能力复用和平台管理的安装，历史快照仅沿用用户可编辑的开关。 */
@Component("gpu-operator")
@RequiredArgsConstructor
public final class GpuInstallHandler implements ComponentInstallHandler {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final K8sComponentClient client;
    private final PlatformComponentOperationMapper mapper;

    /** GPU 复用和安装都只在依赖检查前探测一次，保留原来的拒绝顺序。 */
    public GpuOperatorPreflightDTO preflight(String clusterId, ComponentAction action) {
        // 按当前集群的节点、驱动和组件归属确认可用操作。
        GpuOperatorPreflightDTO live = client.gpuPreflight(clusterId);
        if (action == ComponentAction.REUSE) {
            if (!GpuOperatorPolicy.reusable(live)) {
                reject("当前探测结果无法确认可复用的外部 GPU 组件");
            }
            return live;
        }
        if (action != ComponentAction.INSTALL && action != ComponentAction.UPGRADE) {
            reject("无效的 GPU 组件操作");
        }
        // 外部组件冲突、权限不足或不支持 DRA 时禁止提交 Helm。
        reject(GpuOperatorPolicy.helmBlock(live));
        return live;
    }

    /** 复用外部能力只记录一次成功探测，无需创建异步安装任务。 */
    public Long recordReuse(String clusterId, String profile, String operator, GpuOperatorPreflightDTO p) {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setClusterId(clusterId);
        op.setProfile(profile);
        op.setComponentCode(GpuOperatorPolicy.CODE);
        op.setAction(ComponentAction.REUSE.name());
        op.setStatus("SUCCESS");
        op.setStartedAt(new Date());
        op.setFinishedAt(op.getStartedAt());
        op.setOperator(operator);
        // 复用只记录本次探测摘要，不执行安装后的第二次探测。
        op.setMessage("复用已有 GPU 能力；" + GpuComponent.summary(p));
        // 复用外部 GPU 能力无需部署 release，快照只记录预检结果。
        op.setReleaseNames("[]");
        op.setValuesSnapshot(JSON.writeValueAsString(Map.of("__gpuPreflight", p)));
        mapper.insert(op);
        return op.getId();
    }

    @Override
    public Prepared prepareInputs(InstallForm form) {
        return new GpuInstall(form.request().getClusterId(), form.preflight());
    }

    /** 安装前的探测只在当前提交中使用，安装完成后重新探测。 */
    @RequiredArgsConstructor
    private final class GpuInstall implements Prepared {
        private final String clusterId;
        private final GpuOperatorPreflightDTO preflight;

        @Override
        public InstallValues beforeMerge(InstallForm form, InstallValues values) {
            // 只允许编辑驱动、NFD 开关，已存在外部 NFD 时不允许重复安装。
            Map<String, Object> editable = inputs(preflight, values.editable());
            Map<String, Map<String, Object>> previous = values.previous();
            if ("PLATFORM".equals(preflight.getReleaseOwnership())
                    && !previous.containsKey(GpuOperatorPolicy.RELEASE)) {
                reject("发现平台 release，但没有可恢复的安装策略快照，请先核对操作记录");
            }
            Map<String, Object> saved = previous.getOrDefault(GpuOperatorPolicy.RELEASE, Map.of());
            // 不重放上次根据节点探测得到的派生参数。
            return new InstallValues(editable, Map.of(GpuOperatorPolicy.RELEASE, savedSwitches(saved)));
        }

        @Override
        public List<ReleaseSpec> executionReleases(List<ReleaseSpec> releases) {
            // 用提交时的探测结果计算本次驱动、NFD 开关和部署模式，快照保留原始选择。
            return List.of(forHelm(preflight, releases.getFirst()));
        }

        @Override
        public void completeResult(PlatformComponentOperation done) {
            try {
                // 安装后重新探测 GPU 状态，节点能否运行 CUDA 仍需单独验收。
                GpuOperatorPreflightDTO after = client.gpuPreflight(clusterId);
                // 将节点状态追加到原有 Helm 提示之后，两者共用操作摘要的长度上限。
                String summary = GpuComponent.summary(after) + "。节点 CUDA 验收待执行";
                done.setMessage(truncate(joinNotes(done.getMessage(), summary), 1000));
            } catch (RuntimeException unavailable) {
                // 验收信息缺失不改变 Helm 成功状态，保留原提示并追加待探测说明。
                done.setMessage(truncate(joinNotes(done.getMessage(), "Helm 已完成，节点状态待重新探测"), 1000));
            }
        }
    }

    /** 只继承驱动和 NFD 开关，避免把旧分配模式的配置带入 DRA。 */
    private static Map<String, Object> savedSwitches(Map<String, Object> previous) {
        Map<String, Object> switches = new LinkedHashMap<>();
        for (String group : List.of("driver", "nfd")) {
            if (previous.get(group) instanceof Map<?, ?> section && section.get("enabled") instanceof Boolean enabled) {
                switches.put(group, Map.of("enabled", enabled));
            }
        }
        return switches;
    }

    /** 拒绝配方以外的 DRA 选项，发现外部 NFD 时禁止重复部署。 */
    private static Map<String, Object> inputs(GpuOperatorPreflightDTO p, Map<String, Object> user) {
        Map<String, Object> values = new LinkedHashMap<>();
        if (user != null) {
            // 显式拒绝未支持的键，不能由通用合并静默忽略。
            requireSupportedKeys(user);
            values.putAll(user);
        }
        // 检测到外部 NFD 时，即使用户没传开关，也要显式关闭此次安装中的 NFD。
        if ("EXTERNAL".equals(p.getNfdOwnership())) {
            if (Boolean.TRUE.equals(values.get("nfd.enabled"))) {
                reject("已有外部 NFD，请选择复用现有 NFD");
            }
            values.put("nfd.enabled", false);
        }
        return values;
    }

    /** 限定用户可以提交的 GPU 开关。 */
    private static void requireSupportedKeys(Map<String, Object> user) {
        for (String key : user.keySet()) {
            if (!List.of("driver.enabled", "nfd.enabled").contains(key)) {
                reject("DRA 不接受安装选项 " + key);
            }
        }
    }

    /** 用实时节点状态复核合并后的策略，成功后保留原有发布元数据。 */
    private static ReleaseSpec forHelm(GpuOperatorPreflightDTO p, ReleaseSpec release) {
        Map<String, Object> values = release.contractValues();
        // 阻止历史策略与当前驱动或 NFD 归属冲突。
        reject(GpuOperatorPolicy.valuesBlock(p, values));
        return release.withContractValues(values);
    }

    /** 有阻断原因时沿用 GPU 表单的业务错误码。 */
    private static void reject(String reason) {
        if (reason != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, reason);
        }
    }
}
