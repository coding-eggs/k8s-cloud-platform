package com.coding.common.config;

import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverter;
import io.swagger.v3.core.converter.ModelConverterContext;
import io.swagger.v3.core.util.Json;
import io.swagger.v3.oas.models.media.ComposedSchema;
import io.swagger.v3.oas.models.media.Schema;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.lang.annotation.Annotation;
import java.util.Iterator;

/** 仅在加载 Swagger Core 的服务中处理 OpenAPI 引用属性。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass(ModelConverter.class)
public class OpenApiFieldConfiguration {

    /** 由 SpringDoc 注册到模型解析链中，不参与业务 JSON 序列化。 */
    @Bean
    public ModelConverter fieldDescriptionConverter() {
        return this::resolveField;
    }

    /** OpenAPI 3.0 的引用不能直接携带同级描述，用单项 allOf 保留原引用。 */
    private Schema<?> resolveField(AnnotatedType type, ModelConverterContext context, Iterator<ModelConverter> chain) {
        Schema<?> schema = chain.hasNext() ? chain.next().resolve(type, context, chain) : null;
        if (schema == null || schema.get$ref() == null || !type.isSchemaProperty() || type.getCtxAnnotations() == null) {
            return schema;
        }
        for (Annotation annotation : type.getCtxAnnotations()) {
            if (annotation instanceof io.swagger.v3.oas.annotations.media.Schema field
                    && !field.description().isBlank()) {
                // 先还原共享模型自身的描述，当前字段的说明只写在引用外层，避免影响其他引用。
                restoreModelDescription(type, context, schema.get$ref(), field.description());
                return new ComposedSchema().addAllOfItem(schema).description(field.description());
            }
        }
        return schema;
    }

    /** 解析器可能将第一个引用字段的说明写到共享模型上，保留模型自身声明的说明。 */
    private void restoreModelDescription(AnnotatedType type, ModelConverterContext context, String ref, String text) {
        Schema<?> model = context.getDefinedModels().get(ref.substring(ref.lastIndexOf('/') + 1));
        if (model == null || !text.equals(model.getDescription()) || type.getType() == null) {
            return;
        }
        Class<?> rawClass = Json.mapper().constructType(type.getType()).getRawClass();
        io.swagger.v3.oas.annotations.media.Schema declared =
                rawClass.getAnnotation(io.swagger.v3.oas.annotations.media.Schema.class);
        model.setDescription(declared == null || declared.description().isBlank() ? null : declared.description());
    }
}
