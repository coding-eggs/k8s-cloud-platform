package com.coding.k8sserver.controllers;

import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.k8score.pipeline.NodeField;
import io.swagger.v3.core.converter.ModelConverters;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 两个模块的 Option 在执行面文档中同时出现，必须引用各自的选项模型。 */
class OpenApiModelNameTest {

    @Test
    void distinguishesPipelineOptionsFromGpuOptions() {
        ModelConverters converters = new ModelConverters();
        assertThat(converters.readAll(NodeField.class)).containsKey("PipelineNodeFieldOption").doesNotContainKey("Option");
        assertThat(converters.readAll(GpuRequestOptions.class)).containsKey("GpuRequestOption").doesNotContainKey("Option");
    }
}
