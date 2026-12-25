package com.coding.platformapi.controllers;

import com.coding.platformapi.services.AppPromotionService;
import com.coding.platformapi.services.PipelineAutoDeployService;
import com.coding.platformapi.services.SnapshotAutomationService;
import io.swagger.v3.core.converter.ModelConverters;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/** 校验控制器和服务声明的同名请求及部署目标在 API 文档中的实际名称。 */
class OpenApiModelNameTest {

    @Test
    void distinguishesRequestsAndDeploymentTargets() {
        ModelConverters converters = new ModelConverters();
        assertThat(converters.read(AppMonitoringController.Request.class)).containsOnlyKeys("AppMonitoringRequest");
        assertThat(converters.read(SnapshotAutomationService.Request.class)).containsOnlyKeys("SnapshotAutomationRequest");
        assertThat(converters.read(AppPromotionService.Target.class)).containsOnlyKeys("AppPromotionTarget");
        assertThat(converters.read(PipelineAutoDeployService.Target.class)).containsOnlyKeys("PipelineAutoDeployTarget");
    }
}
