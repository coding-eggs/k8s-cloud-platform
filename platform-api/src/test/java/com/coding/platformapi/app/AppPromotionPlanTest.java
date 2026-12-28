package com.coding.platformapi.app;

import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppService;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mockStatic;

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

    private static AppPromotionPlan singleService(Map<String, Object> source, Map<String, Object> live,
                                                  Map<String, Object> draft, List<Map<String, Object>> bindings) {
        return AppPromotionPlan.build(new AppSnapshot(Map.of("api", source), List.of()),
                new AppSnapshot(Map.of("api", live), List.of()), List.of(row(draft)),
                List.of("api"), Map.of("api", bindings), List.of());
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
        // 未选的线上服务仍保存在快照中，渲染和实际下发只处理本次选择的节点。
        assertThat(plan.next().publishing()).containsOnlyKeys("api");
        assertThat(plan.next().retainedNodes()).containsExactly("side");
        AppSnapshot restored = AppSnapshot.parse(plan.next().toJson());
        assertThat(restored.retainedNodes()).containsExactly("side");
        assertThat(restored.publishing()).containsOnlyKeys("api");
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

    @Test
    void missingNamesFollowSourceOrderButNewValuesFollowBindingOrder() {
        Map<String, Object> source = service(TAG, 2, List.of(
                Map.of("name", "DB", "value", "${dev.host}:${dev.port}/${dev.host}"),
                Map.of("name", "REGION", "value", "dev"),
                Map.of("name", "MODE", "value", "debug"),
                Map.of("name", "CERT", "kind", "SECRET", "secretName", "dev-cert", "secretKey", "ca")));
        Map<String, Object> region = Map.of("name", "REGION", "kind", "LITERAL", "value", "prod");
        Map<String, Object> target = service("old", 4, List.of(region));
        Map<String, Object> draftMode = Map.of("name", "MODE", "kind", "LITERAL", "value", "draft");
        Map<String, Object> draft = service("future", 6, List.of(region, draftMode));
        Map<String, Object> cert = Map.of("name", "CERT", "kind", "SECRET", "secretName", "prod-cert", "secretKey", "ca");

        // 草稿已填 MODE，目标线上仍缺少它。请求中省略 kind 时按 LITERAL 校验。
        AppPromotionPlan result = singleService(source, target, draft, List.of(cert,
                Map.of("name", "MODE", "value", "release", "extra", "ignored"),
                Map.of("name", "DB", "kind", "ref", "value", "${prod.host}")));

        assertThat(result.problems()).isEmpty();
        AppPromotionPlan.ServiceChange change = result.services().getFirst();
        assertThat(change.missingEnv()).containsExactly("DB", "MODE", "CERT");
        assertThat(change.sourceReferences()).isEqualTo(Map.of("DB", List.of("dev.host", "dev.port")));
        assertThat(change.draftPending()).isTrue();
        Map<String, Object> mode = Map.of("name", "MODE", "kind", "LITERAL", "value", "release");
        assertThat(result.next().services().get("api")).containsEntry("env", List.of(region, cert, mode, TARGET_VAR));
        Map<String, Object> patched = AppSnapshot.parseMap(result.patches().getFirst().getDesiredJson());
        assertThat(patched).containsEntry("imageTag", "future").containsEntry("replicas", 6)
                .containsEntry("env", List.of(region, draftMode, cert, TARGET_VAR));
    }

    @Test
    void typeMismatchStaysWithItsNameWhenNormalizationReturnsAnotherOrder() {
        Map<String, Object> db = Map.of("name", "DB", "kind", "REF", "value", "prod.host");
        Map<String, Object> mode = Map.of("name", "MODE", "kind", "LITERAL", "value", "release");
        Map<String, Object> source = service(TAG, 1, List.of(TARGET_VAR, mode));
        Map<String, Object> target = service("old", 1, List.of());
        List<Map<String, Object>> requested = List.of(db, mode);

        // 只调换真实规整结果的顺序。两个值都被识别为普通文本，只有 DB 声明了依赖引用。
        List<Map<String, Object>> reversed = AppServiceDesired.normalizeEnv(requested).reversed();
        try (MockedStatic<AppServiceDesired> desired = mockStatic(AppServiceDesired.class, CALLS_REAL_METHODS)) {
            desired.when(() -> AppServiceDesired.normalizeEnv(requested)).thenReturn(reversed);
            AppPromotionPlan result = singleService(source, target, target, requested);
            assertThat(result.problems()).containsExactly("api：DB 的值与所选类型不符，依赖引用请填写 ${依赖.字段}");
        }
    }

    @Test
    void duplicateAndExtraBindingsKeepTheFirstValueAndReportMissingNamesBeforeKindConflicts() {
        Map<String, Object> source = service(TAG, 1, List.of(
                TARGET_VAR, Map.of("name", "A"), Map.of("name", "B"), Map.of("name", "C")));
        Map<String, Object> target = service("old", 1, List.of());
        AppPromotionPlan result = singleService(source, target, target, List.of(
                TARGET_VAR, Map.of("name", "DB", "value", "duplicate"), Map.of("name", "extra"),
                Map.of("name", "B", "kind", "LITERAL", "value", "${x.host}"),
                Map.of("name", "A", "kind", "REF", "value", "literal")));

        assertThat(result.problems()).containsExactly(
                "api：只允许为目标缺少的变量提供一次绑定", "api：只允许为目标缺少的变量提供一次绑定",
                "api：请填写目标环境变量 C",
                "api：B 的值与所选类型不符，依赖引用请填写 ${依赖.字段}",
                "api：A 的值与所选类型不符，依赖引用请填写 ${依赖.字段}");
        // 类型不符会阻断提交，但预览仍展示规整后的候选配置。
        assertThat(result.next().services().get("api")).containsEntry("env", List.of(TARGET_VAR,
                Map.of("name", "B", "kind", "REF", "value", "${x.host}"),
                Map.of("name", "A", "kind", "LITERAL", "value", "literal")));
    }

    @Test
    void rejectedBindingsLeaveTheFailedServiceUntouchedAndContinueWithNextService() {
        Map<String, Object> target = service("old", 1, List.of());
        AppSnapshot live = new AppSnapshot(Map.of("api", target, "jobs", target), List.of());
        AppSnapshot source = new AppSnapshot(Map.of("api", service(TAG, 1, List.of(TARGET_VAR)),
                "jobs", service(TAG, 2, List.of())), List.of());
        PlatformAppService jobs = row(target);
        jobs.setId(23L);
        jobs.setServiceKey("jobs");
        Map<String, Object> invalid = Map.of("name", "DB", "kind", "SECRET", "secretName", "prod-db");

        AppPromotionPlan result = AppPromotionPlan.build(source, live, List.of(row(target), jobs),
                List.of("api", "jobs"), Map.of("api", List.of(invalid)), List.of());

        assertThat(result.problems()).containsExactly("api：环境变量 DB 引用 Secret 时必须填 Secret 名和键");
        assertThat(result.services()).extracting(AppPromotionPlan.ServiceChange::key).containsExactly("api", "jobs");
        assertThat(result.next().services().get("api")).isEqualTo(target);
        assertThat(result.next().services().get("jobs")).containsEntry("imageTag", TAG);
        assertThat(result.patches()).singleElement().satisfies(patch -> {
            assertThat(patch.getServiceKey()).isEqualTo("jobs");
            assertThat(patch.getId()).isEqualTo(23L);
            assertThat(patch.getVersion()).isEqualTo(2);
        });
    }

    @Test
    void selectionAndCanaryErrorsKeepTheirOrderAndOnlyEligibleRowsGetPreviewDetails() {
        Map<String, Object> target = service("old", 1, List.of());
        Map<String, Object> canary = new LinkedHashMap<>(service(TAG, 1, List.of()));
        canary.put(AppCanary.KEY, Map.of("desired", target));
        AppSnapshot source = new AppSnapshot(Map.of("api", canary, "jobs", target, "new", target), List.of());
        AppSnapshot live = new AppSnapshot(Map.of("api", target, "jobs", target, "other", canary), List.of());
        PlatformAppService jobs = row(target);
        jobs.setServiceKey("jobs");
        jobs.setPendingDelete(true);

        // 目标未勾选服务的灰度也会阻断整次晋级，选中项仍逐一核对。
        AppPromotionPlan result = AppPromotionPlan.build(source, live, List.of(row(target), jobs),
                List.of("api", "jobs", "new", "other"), Map.of("outside", List.of()), List.of());

        assertThat(result.problems()).containsExactly("环境变量绑定只能用于已选择的服务",
                "目标应用有正在灰度的服务，请先完成全量或回退",
                "api：来源服务处于灰度中，请选择完成全量或回退后的发布",
                "jobs：源发布和目标线上必须有同名服务，目标服务不能待删除",
                "new：源发布和目标线上必须有同名服务，目标服务不能待删除",
                "other：源发布和目标线上必须有同名服务，目标服务不能待删除");
        assertThat(result.services()).extracting(AppPromotionPlan.ServiceChange::key).containsExactly("api");
    }

    @Test
    void draftOtelConflictBlocksTheWholeServicePatch() {
        // 线上可用的变量与草稿中的可观测设置冲突时，不能污染草稿或部分更新服务。
        Map<String, Object> variable = Map.of("name", "OTEL_SERVICE_NAME", "kind", "LITERAL", "value", "api");
        Map<String, Object> target = service("old", 1, List.of());
        Map<String, Object> draft = new LinkedHashMap<>(target);
        draft.put("otel", Map.of("language", "java"));
        AppPromotionPlan result = singleService(service(TAG, 1, List.of(variable)), target, draft, List.of(variable));

        assertThat(result.problems()).singleElement().asString().contains("api", "草稿", "OTEL_SERVICE_NAME");
        assertThat(result.next().services().get("api")).isEqualTo(target);
        assertThat(result.patches()).isEmpty();
        assertThat(result.services()).hasSize(1);
    }

    @Test
    void onlyAnUnchangedLiveNodePortMayBeOutsideTheCurrentRange() {
        Map<String, Object> target = new LinkedHashMap<>(service("old", 1, List.of()));
        target.put("port", 8080);
        target.put("expose", "nodeport");
        target.put("nodePort", 20001);
        AppPromotionPlan imageOnly = singleService(service(TAG, 1, List.of()), target, target, List.of());
        assertThat(imageOnly.problems()).isEmpty();
        assertThat(imageOnly.next().services().get("api")).containsEntry("nodePort", 20001);

        AppPromotionPlan bound = singleService(service(TAG, 1, List.of(TARGET_VAR)), target, target, List.of(TARGET_VAR));
        assertThat(bound.problems()).isEmpty();
        assertThat(bound.next().services().get("api")).containsEntry("nodePort", 20001);
        assertThat(AppSnapshot.parseMap(bound.patches().getFirst().getDesiredJson())).containsEntry("nodePort", 20001);

        Map<String, Object> changed = new LinkedHashMap<>(target);
        changed.put("nodePort", 20002);
        Map<String, Object> source = service(TAG, 1, List.of(TARGET_VAR));
        for (Map<String, Object> live : List.of(target, service("old", 1, List.of()))) {
            AppPromotionPlan conflict = singleService(source, live, changed, List.of(TARGET_VAR));
            assertThat(conflict.problems()).singleElement().asString().contains("NodePort");
            assertThat(conflict.patches()).isEmpty();
        }
    }

    @Test
    void buildSourceAloneNeverChangesAnIdenticalImage() {
        Map<String, Object> manual = service(TAG, 1, List.of());
        Map<String, Object> built = new LinkedHashMap<>(manual);
        built.put("buildSource", Map.of("runName", "run-7"));
        AppPromotionPlan unchanged = singleService(built, built, built, List.of());
        assertThat(unchanged.problems()).containsExactly("目标已经是所选镜像和配置");
        assertThat(unchanged.patches()).isEmpty();

        AppPromotionPlan added = singleService(built, manual, manual, List.of());
        assertThat(added.problems()).containsExactly("目标已经是所选镜像和配置");
        assertThat(added.next().services().get("api")).isEqualTo(manual);
        assertThat(added.patches()).isEmpty();
        AppPromotionPlan removed = singleService(manual, built, built, List.of());
        assertThat(removed.problems()).containsExactly("目标已经是所选镜像和配置");
        assertThat(removed.next().services().get("api")).isEqualTo(built);
        assertThat(removed.patches()).isEmpty();

        // 镜像确有变化时仍跟随来源，只有绑定变化则保留目标的原有追溯信息。
        Map<String, Object> old = service("old", 1, List.of());
        AppPromotionPlan changed = singleService(built, old, old, List.of());
        assertThat(changed.next().services().get("api")).isEqualTo(built);
        assertThat(AppSnapshot.parseMap(changed.patches().getFirst().getDesiredJson())).isEqualTo(built);
        AppPromotionPlan env = singleService(service(TAG, 1, List.of(TARGET_VAR)), built, built, List.of(TARGET_VAR));
        assertThat(env.problems()).isEmpty();
        assertThat(env.next().services().get("api")).containsEntry("buildSource", built.get("buildSource"));
        assertThat(AppSnapshot.parseMap(env.patches().getFirst().getDesiredJson()))
                .containsEntry("buildSource", built.get("buildSource"));
    }

    private static PlatformAppDependency dependency(String key, String host) {
        PlatformAppDependency dep = new PlatformAppDependency();
        dep.setDepKey(key);
        dep.setType("EXTERNAL");
        dep.setExternalJson(AppSnapshot.JSON.writeValueAsString(Map.of("host", host)));
        return dep;
    }
}
