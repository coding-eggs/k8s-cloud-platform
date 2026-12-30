package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.ComponentUninstallTarget;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ReleaseSpec;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 卸载顺序由组件明确声明，同一发布的多阶段安装只对应一个卸载目标。 */
class UninstallPlanTest {
    private final ReleaseSpec base = new ReleaseSpec("base", "ns", "base", "1", Map.of(), Map.of());
    private final ReleaseSpec app = new ReleaseSpec("app", "ns", "app", "2", Map.of(), Map.of());
    private final ComponentUninstallTarget first = new ComponentUninstallTarget("ns", "app", "app", "2");
    private final ComponentUninstallTarget second = new ComponentUninstallTarget("ns", "base", "base", "1");
    private final UninstallPlan plan = new UninstallPlan(List.of(first, second), "影响说明", "保留说明");

    @Test
    void stagesDoNotDuplicateTargetsOrChangeTheDeclaredOrder() {
        plan.validate(new ComponentRecipe("BUSINESS", List.of(base, app, app.asPrimary()), List.of()));
        assertThat(plan.targets()).containsExactly(first, second);
        assertThat(plan.confirmRelease()).isEqualTo("app");
    }

    /** 操作历史只保存发布名，不能把跨命名空间的同名发布当作可区分的两项。 */
    @Test
    void ambiguousReleaseNamesCannotBeConfirmedOrRecorded() {
        ReleaseSpec other = new ReleaseSpec("app", "other", "app", "2", Map.of(), Map.of());
        ComponentUninstallTarget alias = new ComponentUninstallTarget("other", "app", "app", "2");
        UninstallPlan ambiguous = new UninstallPlan(List.of(first, alias), "影响", "保留");

        assertThatThrownBy(() -> ambiguous.validate(new ComponentRecipe("BUSINESS", List.of(app, other), List.of())))
                .hasMessageContaining("发布");
    }

    @Test
    void unsupportedManifestOrMismatchedReleaseCannotBecomeAnUninstallTarget() {
        assertThatThrownBy(() -> plan.validate(new ComponentRecipe("BUSINESS",
                List.of(base.withApplyMode(ReleaseSpec.APPLY_SERVER_SIDE), app), List.of())))
                .hasMessageContaining("清单");
        assertThatThrownBy(() -> plan.validate(new ComponentRecipe("BUSINESS", List.of(app), List.of())))
                .hasMessageContaining("发布");
        UninstallPlan duplicate = new UninstallPlan(List.of(first, first), "影响", "保留");
        assertThatThrownBy(() -> duplicate.validate(new ComponentRecipe("BUSINESS", List.of(app), List.of())))
                .hasMessageContaining("发布");
    }
}
