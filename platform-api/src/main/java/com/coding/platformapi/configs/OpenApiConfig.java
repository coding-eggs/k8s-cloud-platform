package com.coding.platformapi.configs;

import org.springdoc.core.customizers.OpenApiCustomizer;
import org.springdoc.core.models.GroupedOpenApi;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 定义本服务对外提供的 OpenAPI 文档信息。 */
@Configuration
public class OpenApiConfig {

    /** 提供管理面服务的接口文档元数据。 */
    @Bean
    public GroupedOpenApi platformApi() {

        return GroupedOpenApi.builder()
                .group("platform-api")
                .pathsToMatch("/**")
                .packagesToScan("com.coding.platformapi.controllers")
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
