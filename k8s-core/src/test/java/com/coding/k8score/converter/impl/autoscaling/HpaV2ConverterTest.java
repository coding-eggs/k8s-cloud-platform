package com.coding.k8score.converter.impl.autoscaling;

import com.coding.common.models.k8s.dto.HpaCrossVersionObjectReferenceDTO;
import com.coding.common.models.k8s.dto.HpaDTO;
import io.fabric8.kubernetes.api.model.autoscaling.v2.HorizontalPodAutoscaler;
import io.fabric8.kubernetes.api.model.autoscaling.v2.HorizontalPodAutoscalerSpec;
import io.fabric8.kubernetes.api.model.autoscaling.v2.MetricSpec;
import io.fabric8.kubernetes.api.model.autoscaling.v2.PodsMetricSource;
import io.fabric8.kubernetes.api.model.autoscaling.v2.ResourceMetricSource;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证伸缩目标版本与指标配置的转换。 */
class HpaV2ConverterTest {

    @Test
    void defaultsTheApiVersionForSupportedWorkloadsWhenOmitted() {
        assertThat(convertedVersion("Deployment", null)).isEqualTo("apps/v1");
        assertThat(convertedVersion("StatefulSet", "")).isEqualTo("apps/v1");
    }

    @Test
    void preservesExplicitVersionsAndDoesNotGuessForOtherTargets() {
        assertThat(convertedVersion("Deployment", "extensions/v1beta1")).isEqualTo("extensions/v1beta1");
        assertThat(convertedVersion("CustomWorkload", "example.io/v1")).isEqualTo("example.io/v1");
        assertThat(convertedVersion("CustomWorkload", null)).isNull();
    }

    private static String convertedVersion(String kind, String apiVersion) {
        HpaCrossVersionObjectReferenceDTO ref = new HpaCrossVersionObjectReferenceDTO();
        ref.setKind(kind);
        ref.setName("test-target");
        ref.setApiVersion(apiVersion);
        HpaDTO hpa = new HpaDTO();
        hpa.setScaleTargetRef(ref);
        return new HpaV2Converter().convert(hpa).getSpec().getScaleTargetRef().getApiVersion();
    }

    /** 保留指标声明顺序和缺失的可选名称，多来源并存时仍按原优先级选择。 */
    @Test
    void keepsMetricOrderAndOriginalSourcePriority() {
        MetricSpec pods = new MetricSpec();
        pods.setPods(new PodsMetricSource());
        MetricSpec mixed = new MetricSpec();
        ResourceMetricSource resource = new ResourceMetricSource();
        resource.setName("cpu");
        mixed.setResource(resource);
        mixed.setPods(new PodsMetricSource());
        HorizontalPodAutoscalerSpec spec = new HorizontalPodAutoscalerSpec();
        spec.setMetrics(List.of(pods, mixed));
        HorizontalPodAutoscaler hpa = new HorizontalPodAutoscaler();
        hpa.setSpec(spec);
        HpaDTO result = new HpaV2Converter().revert(hpa);
        assertThat(result.getMetrics()).hasSize(2);
        assertThat(result.getMetrics().getFirst().getPods().getMetricName()).isNull();
        assertThat(result.getMetrics().getLast().getResource().getName()).isEqualTo("cpu");
        assertThat(result.getMetrics().getLast().getPods()).isNull();
    }
}
