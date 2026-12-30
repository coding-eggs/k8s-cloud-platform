package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.GpuOperatorPolicy;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.CoreV1NodeOperations;
import com.coding.k8score.operations.core.GpuOperatorPreflight;
import io.fabric8.kubernetes.client.KubernetesClient;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/** 保护 GPU Operator 的发布身份，并在实际写入前从目标集群重新探测可安装条件。 */
@Component("gpu-operator")
@RequiredArgsConstructor
public final class GpuOperatorLifecycle implements ComponentLifecycle {

    private final KubernetesClientFactory clientFactory;

    /**
     * 所有批次均需核对，防止其他组件使用 GPU 的 Chart 或发布名绕过实时预检。
     *
     * @param request 尚未执行的批次
     * @throws CloudPlatformException 发布标识、操作或执行方式与单条安装契约不符
     */
    public static void checkIdentity(ComponentInstallRequestDTO request) {
        boolean gpu = "gpu-operator".equals(request.getComponentCode());
        ComponentAction action = request.actionType();
        for (ReleaseInstallSpecDTO spec : request.getReleases()) {
            if (!gpu && !"gpu-operator".equals(spec.getChartCode())
                    && !"platform-gpu-operator".equals(spec.getReleaseName())) {
                continue;
            }
            // GPU 安装入口限定单个发布，并核对 Chart、安装空间和发布标识。
            if (!gpu || request.getReleases().size() != 1 || !"gpu-operator".equals(spec.getChartCode())
                    || !"gpu-operator".equals(spec.getNamespace())
                    || !"platform-gpu-operator".equals(spec.getReleaseName()) || spec.getApplyMode() != null
                    || (action != ComponentAction.INSTALL && action != ComponentAction.UPGRADE)) {
                throw new CloudPlatformException(EnumResponseType.ERROR, "GPU Operator release 与安装契约不一致");
            }
        }
    }

    @Override
    public void preflight(ComponentInstallRequestDTO request) {
        // 身份校验已限定批次只有一个 GPU release。
        ReleaseInstallSpecDTO spec = request.getReleases().getFirst();
        KubernetesClient client = clientFactory.getAdminClient(request.getClusterId());
        // 使用当前集群的节点转换器读取 GPU 驱动和设备状态。
        CoreV1NodeOperations nodes = new CoreV1NodeOperations(client, new CoreV1NodeConverter());
        // 重新探测节点、现有控制器和 DRA 资源，不能直接沿用 API 提交时的结果。
        GpuOperatorPreflightDTO live = new GpuOperatorPreflight(client, nodes).inspect(request.getClusterId());
        // 将本次预检与待安装的驱动、NFD 开关一同校验。
        String blocked = GpuOperatorPolicy.valuesBlock(live, spec.getValues());
        if (blocked != null) {
            throw new CloudPlatformException(EnumResponseType.ERROR, blocked);
        }
    }
}
