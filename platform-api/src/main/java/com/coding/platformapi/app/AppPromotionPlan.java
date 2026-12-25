package com.coding.platformapi.app;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppService;

import java.util.*;
import java.util.stream.Collectors;

/**
 * 晋级基于目标线上快照合并镜像，并对目标草稿做逐字段三方合并。
 *
 * @param next 晋级后的目标配置
 * @param services 服务变更清单
 * @param patches 待应用的补丁
 * @param problems 阻碍晋级的问题
 */
public record AppPromotionPlan(AppSnapshot next, List<ServiceChange> services, List<PlatformAppService> patches,
                               List<String> problems) {
    /**
     * 按服务键记录晋级前后的镜像变化。
     *
     * @param key 服务键
     * @param fromImage 变更前的镜像
     * @param toImage 变更后的镜像
     * @param missingEnv 缺少的环境变量
     * @param draftPending 草稿是否有待发布变更
     * @param sourceReferences 源环境引用
     */
    @Schema(description = "应用晋级时单个服务的镜像变化与环境依赖")
    public record ServiceChange(
            @Schema(description = "服务键") String key,
            @Schema(description = "变更前的镜像") String fromImage,
            @Schema(description = "变更后的镜像") String toImage,
            @Schema(description = "缺少的环境变量") List<String> missingEnv,
            @Schema(description = "草稿是否有待发布变更") boolean draftPending,
            @Schema(description = "源环境引用") Map<String,List<String>> sourceReferences) {}

    /** 计算用于比对计划内容的摘要。 */
    public static String digest(Map<String,Object> desired) {
        String image = AppServiceDesired.image(desired);
        int at = image.lastIndexOf('@');
        if (at < 0) {
            return null;
        }
        PipelineImageArtifact artifact = PipelineImageArtifact.from("", image.substring(0, at), image.substring(at + 1));
        return artifact == null ? null : artifact.digest();
    }

    /** 对照源环境与目标环境的配置，生成晋级计划。 */
    public static AppPromotionPlan build(AppSnapshot source, AppSnapshot live, List<PlatformAppService> rows,
                                         List<String> keys, Map<String,List<Map<String,Object>>> bindings,
                                         List<PlatformAppDependency> currentDependencies) {
        Map<String,Map<String,Object>> next = new TreeMap<>(live.services());
        Map<String,PlatformAppService> drafts = rows.stream().collect(Collectors.toMap(PlatformAppService::getServiceKey, r -> r));
        List<ServiceChange> changes = new ArrayList<>();
        List<PlatformAppService> patches = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        Set<String> newBindingRefs = new HashSet<>();
        if (keys.isEmpty()) {
            problems.add("请至少选择一个来源服务");
        }
        if (!keys.containsAll(bindings.keySet())) {
            problems.add("环境变量绑定只能用于已选择的服务");
        }
        if (!AppCanary.activeKeys(live).isEmpty()) {
            problems.add("目标应用有正在灰度的服务，请先完成全量或回退");
        }
        for (String key : keys) {
            Map<String,Object> from = source.services().get(key);
            Map<String,Object> target = live.services().get(key);
            PlatformAppService row = drafts.get(key);
            if (from == null || target == null || row == null || Boolean.TRUE.equals(row.getPendingDelete())) {
                problems.add(key + "：源发布和目标线上必须有同名服务，目标服务不能待删除");
                continue;
            }
            if (AppCanary.of(from) != null) {
                problems.add(key + "：来源服务处于灰度中，请选择完成全量或回退后的发布");
            }
            if (digest(from) == null) {
                problems.add(key + "：来源镜像缺少有效的不可变 sha256 digest");
            }
            Map<String,Object> current = AppSnapshot.parseMap(row.getDesiredJson());
            // 缺失变量按来源与目标线上快照的差集计算。目标草稿中未发布的变量仍需在这里确认绑定。
            Set<String> missing = names(from);
            missing.removeAll(names(target));
            Map<String,List<String>> refs = new LinkedHashMap<>();
            for (AppEnvResolver.AppEnvRow env : AppServiceDesired.envRows(from)) {
                if (!missing.contains(env.name())) {
                    continue;
                }
                List<String> fields = AppEnvResolver.referenceParts(env.value()).stream()
                        .map(parts -> parts[0] + "." + parts[1]).distinct().toList();
                if (!fields.isEmpty()) {
                    refs.put(env.name(), fields);
                }
            }
            changes.add(new ServiceChange(key, AppServiceDesired.image(target), AppServiceDesired.image(from),
                    List.copyOf(missing), !AppPending.changedFields(target, current).isEmpty(), refs));
            Map<String,Object> promoted = new LinkedHashMap<>(target);
            copyImage(from, promoted);
            List<Map<String,Object>> supplied = bindings.getOrDefault(key, List.of());
            List<Map<String,Object>> newEnv = new ArrayList<>();
            Set<String> unresolved = new LinkedHashSet<>(missing);
            for (Map<String,Object> entry : supplied) {
                if (entry == null || !unresolved.remove(entry.get("name"))) {
                    problems.add(key + "：只允许为目标缺少的变量提供一次绑定");
                    continue;
                }
                newEnv.add(entry);
            }
            for (String name : unresolved) {
                problems.add(key + "：请填写目标环境变量 " + name);
            }
            try {
                // 校验并只取白名单字段，历史快照的其他目标字段保持原状。
                if (!newEnv.isEmpty()) {
                    List<Map<String,Object>> additions = AppServiceDesired.normalizeEnv(newEnv);
                    for (int i = 0; i < additions.size(); i++) {
                        String requested = String.valueOf(newEnv.get(i).getOrDefault("kind", "LITERAL"));
                        if (!requested.equalsIgnoreCase(String.valueOf(additions.get(i).get("kind")))) {
                            problems.add(key + "：" + additions.get(i).get("name")
                                    + " 的值与所选类型不符，依赖引用请填写 ${依赖.字段}");
                        }
                    }
                    appendEnv(promoted, additions);
                    AppServiceDesired.normalize(AppCanary.without(promoted));
                    additions.stream().filter(env -> "REF".equals(env.get("kind"))).forEach(env ->
                            newBindingRefs.addAll(AppEnvResolver.referencesIn(String.valueOf(env.get("value")))));
                    newEnv = additions;
                }
            } catch (CloudPlatformException ex) {
                problems.add(key + "：" + ex.getMessage());
                continue;
            }
            next.put(key, promoted);
            // 草稿镜像在用户已显式编辑时保留；相同变量名的草稿值也优先保留。
            Map<String,Object> merged = new LinkedHashMap<>(current);
            if (AppServiceDesired.image(current).equals(AppServiceDesired.image(target))) {
                copyImage(from, merged);
            }
            Set<String> draftNames = names(current);
            appendEnv(merged, newEnv.stream().filter(e -> !draftNames.contains(e.get("name"))).toList());
            if (!merged.equals(current)) {
                PlatformAppService patch = new PlatformAppService();
                patch.setId(row.getId());
                patch.setServiceKey(key);
                patch.setVersion(row.getVersion());
                patch.setUpdatedAt(new Date());
                patch.setDesiredJson(AppSnapshot.JSON.writeValueAsString(merged));
                patches.add(patch);
            }
        }
        if (!keys.isEmpty() && next.equals(live.services()) && problems.isEmpty()) {
            problems.add("目标已经是所选镜像和配置");
        }
        // 已在线上的依赖沿用其已发布的地址与 Secret；未发布的新依赖只带上操作人显式引用的项。
        List<PlatformAppDependency> nextDeps = new ArrayList<>(live.dependencies());
        live.dependencies().forEach(d -> newBindingRefs.remove(d.getDepKey()));
        currentDependencies.stream().filter(d -> newBindingRefs.contains(d.getDepKey())).forEach(nextDeps::add);
        return new AppPromotionPlan(new AppSnapshot(next, nextDeps, live.app()), changes, patches, problems);
    }

    private static void copyImage(Map<String,Object> from, Map<String,Object> to) {
        to.put("imageRepo", from.get("imageRepo"));
        to.put("imageTag", from.get("imageTag"));
        if (from.containsKey("buildSource")) {
            to.put("buildSource", from.get("buildSource"));
        }
        else {
            to.remove("buildSource");
        }
    }

    private static Set<String> names(Map<String,Object> desired) {
        return AppServiceDesired.envRows(desired).stream().map(AppEnvResolver.AppEnvRow::name)
                .collect(Collectors.toCollection(LinkedHashSet::new));
    }

    private static void appendEnv(Map<String,Object> desired, List<Map<String,Object>> entries) {
        if (entries.isEmpty()) {
            return;
        }
        List<Object> env = new ArrayList<>();
        if (desired.get("env") instanceof List<?> existing) {
            env.addAll(existing);
        }
        env.addAll(entries);
        desired.put("env", env);
    }
}
