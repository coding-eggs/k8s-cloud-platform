package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;
import org.springframework.stereotype.Component;

/** Tekton 重放时跳过已完成的 CRD 引导，避免首遍覆盖已有的 TektonConfig。 */
@Component("tekton")
public final class TektonLifecycle implements ComponentLifecycle {

    @Override
    public boolean isBootstrap(ComponentInstallRequestDTO request, ReleaseInstallSpecDTO release) {
        // 首尾必须为同名的 Tekton Operator，且末次包含 TektonConfig 等自定义对象。
        return OperatorBootstrap.matches("tekton-operator", request, release);
    }
}
