package com.coding.common.security;

import com.coding.common.exception.CloudPlatformException;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证不同污点键和通配容忍对控制平面调度的影响。 */
class ControlPlaneSchedulingTest {
    private static final String CONTROL = "node-role.kubernetes.io/control-plane";
    private static final String MASTER = "node-role.kubernetes.io/master";
    private static final Map<String, String> GPU = Map.of("key", "nvidia.com/gpu", "operator", "Exists");

    @Test
    void protectsBothTaintNamesWithExplicitOrDefaultOperatorsAndAnyEffect() {
        for (String key : List.of(CONTROL, MASTER)) {
            deny(Map.of("tolerations", List.of(Map.of("key", key))));
            for (String effect : List.of("", "NoSchedule", "PreferNoSchedule", "NoExecute")) {
                deny(Map.of("tolerations", List.of(GPU, Map.of("key", key, "operator", "Exists", "effect", effect))));
                deny(Map.of("tolerations", List.of(Map.of("key", key, "operator", "Equal", "value", "", "effect", effect))));
            }
        }
    }

    @Test
    void blocksWildcardTolerationsWithMissingOrEmptyKey() {
        deny(Map.of("tolerations", List.of(Map.of("operator", "Exists"))));
        deny(Map.of("tolerations", List.of(Map.of("key", "", "operator", "Exists", "effect", "NoSchedule"))));
        deny(Map.of("tolerations", List.of(Map.of("key", " ", "operator", "Exists", "effect", "NoExecute"))));
    }

    @Test
    void selectorsAndNodeAffinityAreLeftToTheScheduler() {
        for (String key : List.of(CONTROL, MASTER)) {
            allow(Map.of("nodeSelector", Map.of(key, "", "disk", "ssd")));
            for (String operator : List.of("Exists", "In", "Gt", "Lt")) {
                for (String field : List.of("required", "preferred",
                        "requiredDuringSchedulingIgnoredDuringExecution", "preferredDuringSchedulingIgnoredDuringExecution")) {
                    allow(affinity(field, key, operator));
                }
            }
        }
    }

    @Test
    void preservesExclusionsWorkerSchedulingAndPodAffinity() {
        for (String operator : List.of("DoesNotExist", "NotIn")) {
            allow(affinity("required", MASTER, operator));
            allow(affinity("preferredDuringSchedulingIgnoredDuringExecution", CONTROL, operator));
        }
        allow(affinity("requiredDuringSchedulingIgnoredDuringExecution", "nvidia.com/gpu.product", "In"));
        allow(Map.of("nodeSelector", Map.of("node-role.kubernetes.io/worker", ""), "tolerations", List.of(GPU),
                "affinity", Map.of("podAffinity", Map.of("required", List.of(Map.of("topologyKey", CONTROL))))));
        allow(Map.of("nodeName", "worker-1"));
        allow(Map.of());
    }

    private static Map<String, ?> affinity(String field, String key, String operator) {
        Map<String, List<Map<String, String>>> ordinary =
                Map.of("matchExpressions", List.of(Map.of("key", "disk", "operator", "Exists")));
        Map<String, List<Map<String, String>>> match =
                Map.of("matchExpressions", List.of(Map.of("key", key, "operator", operator)));
        Object terms = field.startsWith("required")
                ? Map.of("nodeSelectorTerms", List.of(ordinary, match))
                : List.of(Map.of("weight", 20, "preference", ordinary), Map.of("weight", 60, "preference", match));
        return Map.of("affinity", Map.of("nodeAffinity", Map.of(field, terms)));
    }

    private static void deny(Map<String, ?> spec) {
        assertThatThrownBy(() -> ControlPlaneScheduling.validate(spec))
                .as("拒绝 %s", spec).isInstanceOf(CloudPlatformException.class).hasMessageContaining("控制面");
    }

    private static void allow(Map<String, ?> spec) {
        assertThatCode(() -> ControlPlaneScheduling.validate(spec)).as("保留 %s", spec).doesNotThrowAnyException();
    }
}
