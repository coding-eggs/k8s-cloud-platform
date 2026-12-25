package com.coding.common.config;

import io.swagger.v3.core.converter.AnnotatedType;
import io.swagger.v3.core.converter.ModelConverters;
import io.swagger.v3.core.converter.ResolvedSchema;
import io.swagger.v3.oas.annotations.media.Schema;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** 验证同一类型在多个位置出现时，字段说明与共享模型说明相互独立。 */
class OpenApiFieldConfigurationTest {

    /** 用作多个字段的引用目标。 */
    @Schema(description = "地址")
    static class Address {
        @Schema(description = "城市名称")
        public String city;
    }

    /** 没有类级描述的模型，用于验证字段说明不会成为全局说明。 */
    static class Contact {
        @Schema(description = "联系人姓名")
        public String name;
    }

    /**
     * 同时覆盖直接引用、集合和普通字段。
     *
     * @param from 出发地
     * @param to 目的地
     * @param stops 途经地点
     * @param label 路线名称
     * @param contact 路线联系人
     */
    record Route(@Schema(description = "出发地") Address from,
                 @Schema(description = "目的地") Address to,
                 @Schema(description = "途经地点") List<Address> stops,
                 @Schema(description = "路线名称") String label,
                 @Schema(description = "路线联系人") Contact contact) {
    }

    @Test
    void keepsFieldDescriptionsLocalAndPreservesTypes() {
        ModelConverters converters = new ModelConverters();
        converters.addConverter(new OpenApiFieldConfiguration().fieldDescriptionConverter());
        ResolvedSchema result = converters.resolveAsResolvedSchema(new AnnotatedType(Route.class).resolveAsRef(true));
        io.swagger.v3.oas.models.media.Schema<?> route = result.referencedSchemas.get("Route");
        assertEquals("地址", result.referencedSchemas.get("Address").getDescription());
        assertNull(result.referencedSchemas.get("Contact").getDescription());
        assertEquals("路线联系人", route.getProperties().get("contact").getDescription());
        assertEquals("出发地", route.getProperties().get("from").getDescription());
        assertEquals("目的地", route.getProperties().get("to").getDescription());
        io.swagger.v3.oas.models.media.Schema<?> from = route.getProperties().get("from");
        assertEquals("#/components/schemas/Address", from.getAllOf().getFirst().get$ref());
        assertEquals("途经地点", route.getProperties().get("stops").getDescription());
        assertEquals("array", route.getProperties().get("stops").getType());
        assertEquals("路线名称", route.getProperties().get("label").getDescription());
        assertNull(route.getProperties().get("label").getAllOf());
    }
}
