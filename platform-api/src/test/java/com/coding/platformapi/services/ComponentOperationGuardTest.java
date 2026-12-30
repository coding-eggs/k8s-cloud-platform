package com.coding.platformapi.services;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.mapper.system.PlatformComponentOperationMapper;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.models.ComponentStatusDTO;
import com.coding.platformapi.services.ComponentOperationGuard.Watch;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 使用有正反向依赖的测试配方，不改变生产配方支持的动作。 */
class ComponentOperationGuardTest {
    private final K8sClusterMapper clusters = mock();
    private final PlatformComponentOperationMapper mapper = mock();
    private final ComponentRecipeCatalog catalog = mock();
    private final ClusterComponentService components = mock();
    private final ClusterService service = mock();
    private final ComponentOperationGuard guard =
            new ComponentOperationGuard(mapper, clusters, catalog, service, components);
    private final ComponentRecipe base = ComponentRecipe.builder("BUSINESS", List.of())
            .supportedActions(Set.of(ComponentAction.INSTALL, ComponentAction.UNINSTALL)).build();
    private final ComponentRecipe app = ComponentRecipe.builder("BUSINESS", List.of())
            .requires(List.of("base")).build();

    @BeforeEach
    void setup() {
        when(clusters.lockLifecycle("c")).thenReturn("c");
        when(service.requireProfile("c")).thenReturn("BUSINESS");
        when(catalog.codes()).thenReturn(Set.of("base", "app", "other"));
        when(catalog.recipeOf("base", "BUSINESS")).thenReturn(base);
        when(catalog.recipeOf("app", "BUSINESS")).thenReturn(app);
        when(components.probeDependencies("c")).thenReturn(List.of(
                state("app", "NOT_INSTALLED"), state("base", "INSTALLED_HEALTHY")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"INSTALLED_HEALTHY", "INSTALLED_UNHEALTHY", "UNKNOWN", "missing"})
    void unknownOrInstalledDependentBlocksRemoval(String state) {
        when(components.probeDependencies("c")).thenReturn("missing".equals(state)
                ? List.of() : List.of(state("app", state)));
        assertThatThrownBy(() -> guard.observe("c", "base", base, true)).hasMessageContaining("app");
        verify(mapper, never()).insert(any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"PENDING", "RUNNING", "UNKNOWN"})
    void inFlightOrUnresolvedDependencyChangeCannotBeIgnored(String status) {
        when(mapper.selectLatestPerComponent("c")).thenReturn(List.of(operation(7L, "app", status)));
        assertThatThrownBy(() -> guard.observe("c", "base", base, true)).hasMessageContaining("app");
    }

    /** 两边都已经通过实时预检，先登记的一方必须阻断另一方，包括极短时间内已完成的操作。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void raceAtInsertionRejectsTheSecondSideInEitherOrder(boolean uninstallFirst) {
        Watch remove = guard.observe("c", "base", base, true);
        Watch install = guard.observe("c", "app", app, false);
        PlatformComponentOperation removing = operation(11L, "base", "PENDING");
        removing.setAction("UNINSTALL");
        PlatformComponentOperation installing = operation(12L, "app", "PENDING");
        PlatformComponentOperation first = uninstallFirst ? removing : installing;
        PlatformComponentOperation second = uninstallFirst ? installing : removing;
        when(mapper.insert(first)).thenReturn(1);
        when(mapper.selectLatestPerComponent("c")).thenReturn(List.of(), List.of(first));

        assertThat(guard.insert(first, uninstallFirst ? remove : install)).isEqualTo(1);
        InOrder order = inOrder(clusters, mapper);
        order.verify(clusters).lockLifecycle("c");
        order.verify(mapper).selectLatestPerComponent("c");
        order.verify(mapper).insert(first);
        Watch late = uninstallFirst ? install : remove;
        assertThatThrownBy(() -> guard.insert(second, late)).hasMessageContaining("变化");
        first.setStatus("SUCCESS");
        assertThatThrownBy(() -> guard.insert(second, late)).hasMessageContaining("变化");
        verify(mapper, never()).insert(second);
    }

    @Test
    void newlyInstalledDependentOrAbandonedOperationStopsTheWorker() {
        Watch watch = guard.observe("c", "base", base, true);
        PlatformComponentOperation self = operation(2L, "base", "RUNNING");
        when(mapper.selectLatestPerComponent("c")).thenReturn(List.of(self));
        guard.recheck(watch, 2L);
        when(components.probeDependencies("c")).thenReturn(List.of(state("app", "INSTALLED_HEALTHY")));
        assertThatThrownBy(() -> guard.recheck(watch, 2L)).hasMessageContaining("app");
        self.setStatus("CANCELED");
        assertThatThrownBy(() -> guard.recheck(watch, 2L)).hasMessageContaining("变化");
    }

    /** 读取反向依赖可能需要多次集群请求，探测期间被中止的任务失去下发资格。 */
    @Test
    void operationStoppedDuringDependencyProbeCannotDispatch() {
        Watch watch = guard.observe("c", "base", base, true);
        PlatformComponentOperation self = operation(2L, "base", "RUNNING");
        when(mapper.selectLatestPerComponent("c")).thenReturn(List.of(self));
        when(components.probeDependencies("c")).thenAnswer(call -> {
            self.setStatus("UNKNOWN");
            return List.of(state("app", "NOT_INSTALLED"));
        });

        assertThatThrownBy(() -> guard.recheck(watch, 2L)).hasMessageContaining("变化");
    }

    @Test
    void vanishedPrerequisiteOrChangedProfileStopsInstallation() {
        Watch watch = guard.observe("c", "app", app, false);
        when(mapper.selectLatestPerComponent("c")).thenReturn(List.of(operation(3L, "app", "RUNNING")));
        when(components.probeDependencies("c")).thenReturn(List.of(state("base", "NOT_INSTALLED")));
        assertThatThrownBy(() -> guard.recheck(watch, 3L)).hasMessageContaining("base");
        when(service.requireProfile("c")).thenReturn("MANAGEMENT");
        assertThatThrownBy(() -> guard.recheck(watch, 3L)).hasMessageContaining("变化");
    }

    private static PlatformComponentOperation operation(long id, String code, String status) {
        PlatformComponentOperation op = new PlatformComponentOperation();
        op.setId(id);
        op.setAction("INSTALL");
        op.setComponentCode(code);
        op.setClusterId("c");
        op.setStatus(status);
        return op;
    }

    private static ComponentStatusDTO state(String code, String state) {
        ComponentStatusDTO row = new ComponentStatusDTO();
        row.setCode(code);
        row.setState(state);
        return row;
    }
}
