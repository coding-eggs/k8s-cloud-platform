package com.coding.platformapi.app;

import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformAppDependency;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证晋级时镜像与目标环境绑定的合并。 */
class AppPromotionPlanTest {
    private static final String TAG = "built@sha256:" + "a".repeat(64);
    private static final Map<String, Object> TARGET_VAR = Map.of("name", "DB", "kind", "REF", "value", "${prod.host}");
    private static Map<String,Object> service(String tag, int replicas, List<?> env) {
        return Map.of("imageRepo", "repo/api", "imageTag", tag, "replicas", replicas, "env", env);
    }
    private static PlatformAppService row(Map<String,Object> desired) {
        PlatformAppService row = new PlatformAppService();
        row.setServiceKey("api");
        row.setDesiredJson(AppSnapshot.JSON.writeValueAsString(desired));
        row.setVersion(2);
        return row;
    }
    private static AppPromotionPlan plan(String sourceTag, String draftTag, List<Map<String,Object>> bindings,
                                         List<?> draftEnv) {
        AppSnapshot source = new AppSnapshot(Map.of("api", service(sourceTag, 17,
                List.of(Map.of("name", "DB", "kind", "SECRET", "secretName", "dev-secret", "secretKey", "db")))), List.of());
        AppSnapshot live = new AppSnapshot(Map.of("api", service("old", 4, List.of()),
                "side", service("side", 1, List.of())), List.of(), Map.of("setting", "target"));
        return AppPromotionPlan.build(source, live, List.of(row(service(draftTag, 9, draftEnv))), List.of("api"),
                Map.of("api", bindings), List.of());
    }

    @Test void imageAndNewTargetBindingMergeWithoutPublishingOrLosingDrafts() {
        AppPromotionPlan plan = plan(TAG, "old", List.of(TARGET_VAR), List.of());
        assertThat(plan.problems()).isEmpty();
        assertThat(plan.next().services().get("api")).containsEntry("imageTag", TAG).containsEntry("replicas", 4)
                .containsEntry("env", List.of(TARGET_VAR));
        assertThat(plan.next().services().get("side")).containsEntry("imageTag", "side");
        assertThat(plan.next().app()).containsEntry("setting", "target");
        assertThat(plan.next().toJson()).doesNotContain("dev-secret");
        Map<String,Object> merged = AppSnapshot.parseMap(plan.patches().getFirst().getDesiredJson());
        assertThat(merged).containsEntry("imageTag", TAG).containsEntry("replicas", 9)
                .containsEntry("env", List.of(TARGET_VAR));
    }

    @Test void explicitDraftImageAndConflictingDraftBindingSurvive() {
        Map<String,Object> draftVar = new LinkedHashMap<>(TARGET_VAR);
        draftVar.put("value", "${later.host}");
        AppPromotionPlan plan = plan(TAG, "future", List.of(TARGET_VAR), List.of(draftVar));
        assertThat(plan.patches()).isEmpty();
        assertThat(plan.next().services().get("api")).containsEntry("imageTag", TAG).containsEntry("env", List.of(TARGET_VAR));
    }

    @Test void requiresDigestAndTargetValues() {
        AppPromotionPlan plan = plan("latest", "old", List.of(), List.of());
        assertThat(plan.problems()).anyMatch(p -> p.contains("digest")).anyMatch(p -> p.contains("DB"));
        assertThat(plan.services().getFirst().missingEnv()).containsExactly("DB");
    }

    @Test void incompleteDependencyReferenceIsNotPublishedAsALiteral() {
        Map<String,Object> invalid = Map.of("name", "DB", "kind", "REF", "value", "prod.host");
        AppPromotionPlan result = plan(TAG, "old", List.of(invalid), List.of());
        assertThat(result.problems()).anyMatch(p -> p.contains("DB") && p.contains("引用"));
    }

    @Test void explicitNewBindingCanUseRegisteredDependencyWhileLiveAddressAndUnrelatedDraftArePreserved() {
        PlatformAppDependency liveDb = dependency("db", "live");
        PlatformAppDependency stagedDb = dependency("db", "staged");
        PlatformAppDependency newCache = dependency("cache", "target-cache");
        PlatformAppDependency unused = dependency("unused", "draft-only");
        Map<String,Object> src = service(TAG, 1, List.of(Map.of("name", "URL", "kind", "REF", "value", "${dev.host}")));
        Map<String,Object> target = service("old", 1, List.of());
        AppSnapshot live = new AppSnapshot(Map.of("api", target), List.of(liveDb));
        Map<String, Object> binding =
                Map.<String,Object>of("name", "URL", "kind", "REF", "value", "${db.host}-${cache.host}");
        AppPromotionPlan plan = AppPromotionPlan.build(new AppSnapshot(Map.of("api", src), List.of()), live, List.of(row(target)),
                List.of("api"), Map.of("api", List.of(binding)), List.of(stagedDb, newCache, unused));
        assertThat(plan.problems()).isEmpty();
        assertThat(plan.services().getFirst().sourceReferences().get("URL")).containsExactly("dev.host");
        assertThat(plan.next().dependencies()).containsExactly(liveDb, newCache);
        assertThat(plan.next().toJson()).contains("target-cache", "live").doesNotContain("staged", "draft-only", "dev.host");
    }

    private static PlatformAppDependency dependency(String key, String host) {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey(key);
        dep.setType("EXTERNAL");
        dep.setExternalJson(AppSnapshot.JSON.writeValueAsString(Map.of("host", host)));
        return dep;
    }
}
