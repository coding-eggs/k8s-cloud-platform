package com.coding.k8sserver.configs;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 定义本服务对外提供的 OpenAPI 文档信息。 */
@Configuration
public class OpenApiConfig {

    /** 提供执行面服务的接口文档元数据。 */
    @Bean
    public GroupedOpenApi k8sApi() {
        
        return GroupedOpenApi.builder()
                .group("k8s-server")
                .pathsToMatch("/**")
                .packagesToScan("com.coding.k8sserver.controllers")
                .addOpenApiCustomizer(openApi -> {
                    openApi.getPaths().forEach((path, pathItem) -> {
                        pathItem.readOperations().forEach(operation -> {
                            String tag = (operation.getTags() != null && !operation.getTags().isEmpty())
                                    ? operation.getTags().getFirst()
                                    : "default";

                            String newId = tag + "_" + path.replace("/", "_");
                            operation.setOperationId(newId);
                        });
                    });
                })
                .build();
    }
}
