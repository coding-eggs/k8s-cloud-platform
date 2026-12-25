package com.coding.platformapi.security;

import com.coding.platformapi.controllers.PermissionController;
import org.junit.jupiter.api.Test;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;

import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证权限查询端点声明。 */
class PermissionQueryEndpointTest {

    @Test
    void controller_declares_catalog_and_match() {
        Set<String> endpoints = endpoints();
        assertThat(endpoints).contains("/permission/catalog", "/permission/match");
    }

    private static Set<String> endpoints() {
        Set<String> endpoints = new HashSet<>();
        String base = PermissionController.class.getAnnotation(RequestMapping.class).value()[0];
        for (Method m : PermissionController.class.getDeclaredMethods()) {
            PostMapping pm = m.getAnnotation(PostMapping.class);
            if (pm != null && pm.value().length == 1) {
                endpoints.add(base + pm.value()[0]);
            }
        }
        return endpoints;
    }
}
