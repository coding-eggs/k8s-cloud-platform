package com.coding.platformapi.controllers;

import com.coding.common.audit.Auditable;
import com.coding.platformapi.models.RegistryConnectionView;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证镜像仓库连接视图的字段边界。 */
class RegistryControllerTest {

    // 只允许这四个公开字段，新增字段时必须确认不会泄露凭据。
    @Test
    void connectionViewHasExactlyFourFields() {
        assertThat(RegistryConnectionView.class.getDeclaredFields())
                .extracting(Field::getName)
                .containsExactlyInAnyOrder("id", "name", "type", "endpoint");
    }

    // 镜像补全等高频只读操作不写审计日志。
    @Test
    void noneOfTheEntriesIsAudited() {
        Method[] methods = RegistryController.class.getDeclaredMethods();
        assertThat(methods).extracting(Method::getName)
                .contains("suggest", "browse", "connections");
        assertThat(methods).noneMatch(m -> m.isAnnotationPresent(Auditable.class));
    }
}
