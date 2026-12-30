package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.CalicoHostEndpointStatusDTO;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.models.CalicoInstallRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static com.coding.platformapi.components.install.InstallSupport.asString;
import static com.coding.platformapi.components.install.InstallSupport.firstNonBlank;
import static com.coding.platformapi.components.install.InstallSupport.isBlank;

/** 处理 Calico 网络表单，显式变更 HostEndpoint 时检查可编辑性和资源版本。 */
@Component("calico")
@RequiredArgsConstructor
public final class CalicoInstallHandler implements ComponentInstallHandler {

    /** Calico 支持的封装方式（Installation CR 的 calicoNetwork.ipPools[].encapsulation） */
    private static final List<String> CALICO_ENCAPSULATIONS =
            List.of("IPIP", "VXLAN", "IPIPCrossSubnet", "VXLANCrossSubnet", "None");

    private final K8sComponentClient client;

    @Override
    public Prepared prepareInputs(InstallForm form) {
        if (!form.recipe().calicoNetwork()) {
            return Prepared.NONE;
        }
        // 网段和封装方式可以回填，HostEndpoint 自动创建开关只取本次请求。
        CalicoInstallRequest calico = resolveCalicoInstall(form.request().getCalicoInstall(),
                form.history().platformInputs().get("calicoInstall"));
        if (calico == null || isBlank(calico.getPodCidr()) || isBlank(calico.getEncapsulation())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "请填写 Calico 的 Pod CIDR 与封装方式（写错会立即中断集群网络）");
        }
        return new CalicoInstall(calico);
    }

    /** 同一份网络配置用于模板和快照，HostEndpoint 操作仅交给本次执行。 */
    @RequiredArgsConstructor
    private final class CalicoInstall implements Prepared {
        private final CalicoInstallRequest calico;

        @Override
        public InstallValues beforeMerge(InstallForm form, InstallValues values) {
            if (calico.getHostEndpointAutoCreate() != null) {
                // 操作和升级归属已通过校验，首装清空旧版本号，升级检查版本是否仍然有效。
                validateCalicoHostEndpoint(form.request().getClusterId(), form.action(), calico);
            }
            return values;
        }

        @Override
        public List<ReleaseSpec> resolveValues(List<ReleaseSpec> releases, Map<String, String> variables) {
            variables.put("calico.podCidr", calico.getPodCidr());
            variables.put("calico.encapsulation", calico.getEncapsulation());
            // 两个网络变量均已校验，按配方声明的路径渲染 IP 池。
            return InstallValues.resolve(releases, variables);
        }

        @Override
        public void writeSnapshot(Map<String, Object> platform) {
            // 只回填网络参数，避免重放旧的 HostEndpoint 开关和资源版本。
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("podCidr", calico.getPodCidr());
            c.put("encapsulation", calico.getEncapsulation());
            platform.put("calicoInstall", c);
        }

        @Override
        public void configureSpec(ReleaseInstallSpecDTO spec) {
            // 仅 tigera-operator 负责下发本次显式指定的 HostEndpoint 开关。
            if ("tigera-operator".equals(spec.getChartCode()) && calico.getHostEndpointAutoCreate() != null) {
                spec.setCalicoHostEndpointAutoCreate(calico.getHostEndpointAutoCreate());
                spec.setCalicoHostEndpointResourceVersion(calico.getHostEndpointResourceVersion());
            }
        }
    }

    /** Calico 的网段和封装方式可沿用历史快照，HostEndpoint 设置仅取本次提交。 */
    @SuppressWarnings("unchecked")
    private CalicoInstallRequest resolveCalicoInstall(CalicoInstallRequest requested, Object previous) {
        Map<String, Object> prev = previous instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
        CalicoInstallRequest out = new CalicoInstallRequest();
        // 开关只取本次提交。网络参数可沿用上次安装值，不能从快照重放控制器配置。
        if (requested != null && requested.getHostEndpointAutoCreate() != null) {
            out.setHostEndpointAutoCreate(requested.getHostEndpointAutoCreate());
            out.setHostEndpointResourceVersion(requested.getHostEndpointResourceVersion());
        }
        out.setPodCidr(firstNonBlank(
                requested == null ? null : requested.getPodCidr(), asString(prev.get("podCidr"))));
        out.setEncapsulation(firstNonBlank(
                requested == null ? null : requested.getEncapsulation(),
                asString(prev.get("encapsulation"))));
        if (isBlank(out.getPodCidr()) && isBlank(out.getEncapsulation())) {
            return null;
        }
        // 表单是下拉，API 调用方不受它约束：Calico 收到未知封装方式不会报错退出，
        // 而是装完跨节点 Pod 不通（排查成本极高），所以这里必须拒。
        if (!isBlank(out.getEncapsulation()) && !CALICO_ENCAPSULATIONS.contains(out.getEncapsulation())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "不支持的 Calico 封装方式：" + out.getEncapsulation()
                            + "（可选 IPIP / VXLAN / IPIPCrossSubnet / VXLANCrossSubnet / None）");
        }
        return out;
    }

    /** 在启动异步升级前提示过期或只读配置，实际写入仍由 k8s-server 校验资源版本。 */
    private void validateCalicoHostEndpoint(String clusterId, ComponentAction action, CalicoInstallRequest calico) {
        if (action == ComponentAction.INSTALL) {
            calico.setHostEndpointResourceVersion(null);
            return;
        }
        if (action != ComponentAction.UPGRADE || isBlank(calico.getHostEndpointResourceVersion())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "修改 HostEndpoint 需要当前配置版本，请重新探测 Calico 后再提交");
        }
        // 升级前重新读取集群配置，核对 HostEndpoint 是否仍可编辑且资源版本与表单一致。
        CalicoHostEndpointStatusDTO live = client.calicoHostEndpoint(clusterId);
        if (live == null || !live.editable() || live.enabled() == null) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    live != null && !isBlank(live.reason()) ? live.reason() : "无法确认 HostEndpoint 配置可修改，请重新探测 Calico");
        }
        if (!calico.getHostEndpointResourceVersion().equals(live.resourceVersion())) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "HostEndpoint 配置已变化，请重新探测 Calico 后再提交");
        }
    }
}
