package com.coding.k8sserver.components.install;

import com.coding.common.models.k8s.dto.ComponentInstallRequestDTO;
import com.coding.common.models.k8s.dto.ReleaseInstallSpecDTO;

import java.util.List;

/** 两阶段 Operator 首次只安装 CRD，最后一次同名发布负责提交自定义对象。 */
final class OperatorBootstrap {

    private OperatorBootstrap() {
    }

    /** 只允许跳过配对成功的第一条发布，保留两个阶段之间的其他 Chart。 */
    static boolean matches(String chart, ComponentInstallRequestDTO request, ReleaseInstallSpecDTO spec) {
        List<ReleaseInstallSpecDTO> releases = request.getReleases();
        if (releases.size() < 2 || spec != releases.getFirst() || !chart.equals(spec.getChartCode())) {
            return false;
        }
        ReleaseInstallSpecDTO last = releases.getLast();
        return spec.getChartCode().equals(last.getChartCode())
                && spec.getReleaseName().equals(last.getReleaseName())
                && spec.getNamespace().equals(last.getNamespace())
                && last.getValues() != null && last.getValues().containsKey("extraObjects");
    }
}
