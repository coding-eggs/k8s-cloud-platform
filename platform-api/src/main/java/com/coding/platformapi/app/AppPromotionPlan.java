package com.coding.platformapi.app;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.pipeline.PipelineImageArtifact;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppService;
import com.coding.platformapi.services.AppCopyBindings;
import io.swagger.v3.oas.annotations.media.Schema;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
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

    /** 从服务镜像引用中提取有效的 SHA-256 摘要，缺失或格式不合法时返回 null。 */
    public static String digest(Map<String,Object> desired) {
        String image = AppServiceDesired.image(desired);
        int at = image.lastIndexOf('@');
        if (at < 0) {
            return null;
        }
        PipelineImageArtifact artifact = PipelineImageArtifact.from("", image.substring(0, at), image.substring(at + 1));
        return artifact == null ? null : artifact.digest();
    }

    /**
     * 基于目标线上版本生成晋级快照，目标草稿的待写变更单独返回。
     *
     * @param source 来源发布快照
     * @param live 目标线上快照
     * @param rows 目标服务草稿及其版本
     * @param keys 本次选择的来源服务键
     * @param bindings 按服务键提供的目标环境变量绑定
     * @param currentDependencies 目标环境当前登记的依赖
     * @return 晋级快照、预览明细、草稿补丁及阻断问题，有问题时仍保留已生成的明细
     */
    public static AppPromotionPlan build(AppSnapshot source, AppSnapshot live, List<PlatformAppService> rows,
                                         List<String> keys, Map<String, List<Map<String, Object>>> bindings,
                                         List<PlatformAppDependency> currentDependencies) {
        // 未选服务沿用目标线上配置，不能把待发布的草稿带入快照。
        Map<String, Map<String, Object>> next = new TreeMap<>(live.services());
        Map<String, PlatformAppService> drafts = rows.stream()
                .collect(Collectors.toMap(PlatformAppService::getServiceKey, r -> r));
        List<ServiceChange> changes = new ArrayList<>();
        List<PlatformAppService> patches = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        Set<String> newBindingRefs = new HashSet<>();
        if (keys.isEmpty()) {
            problems.add("请至少选择一个来源服务");
        }
        if (!new HashSet<>(keys).containsAll(bindings.keySet())) {
            problems.add("环境变量绑定只能用于已选择的服务");
        }
        // 目标应用任一服务处于灰度时都阻断提交，仍继续收集选中服务的预览信息。
        if (!AppCanary.activeKeys(live).isEmpty()) {
            problems.add("目标应用有正在灰度的服务，请先完成全量或回退");
        }
        for (String key : keys) {
            Map<String, Object> from = source.services().get(key);
            Map<String, Object> target = live.services().get(key);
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
            Map<String, Object> current = AppSnapshot.parseMap(row.getDesiredJson());
            // 先记录缺失变量和镜像差异，即使绑定校验失败，预览仍需展示这些信息。
            ServiceChange change = describeChange(key, from, target, current);
            changes.add(change);

            Map<String, Object> promoted = new LinkedHashMap<>(target);
            // 从来源继承镜像及构建信息，其他配置继续使用目标线上值。
            copyImage(from, promoted);
            Map<String, Object> merged;
            try {
                // 只补目标线上缺少的变量，草稿也使用这批规整后的绑定。
                List<Map<String, Object>> additions = mergeBindings(change, bindings.getOrDefault(key, List.of()),
                        promoted, problems);
                // 补入同一批变量后，线上和草稿两份配置均有效，才能生成本服务的发布内容与补丁。
                merged = mergeDraft(current, target, from, additions);
                // 仅从新增的目标绑定收集依赖，来源环境的引用只用于预览。
                additions.stream().filter(env -> "REF".equals(env.get("kind")))
                        .map(env -> AppEnvResolver.referencesIn(String.valueOf(env.get("value"))))
                        .forEach(newBindingRefs::addAll);
            } catch (CloudPlatformException ex) {
                // 配置校验异常时，当前服务不更新快照和草稿，继续检查其他服务。
                problems.add(key + "：" + ex.getMessage());
                continue;
            }
            next.put(key, promoted);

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
        // 快照保留完整的线上状态，未选服务复用上一版清单，缺失清单由渲染预检阻断。
        Set<String> retained = live.retainedFor(keys, next);
        return new AppPromotionPlan(new AppSnapshot(next, nextDeps, live.app(), retained), changes, patches, problems);
    }

    /** 变量缺口按来源与目标线上快照比较，草稿中的未发布值不能代替本次绑定。 */
    private static ServiceChange describeChange(String key, Map<String, Object> from, Map<String, Object> target,
                                                Map<String, Object> current) {
        Set<String> missing = names(from);
        missing.removeAll(names(target));
        Map<String, List<String>> refs = new LinkedHashMap<>();
        for (AppEnvResolver.AppEnvRow env : AppServiceDesired.envRows(from)) {
            if (!missing.contains(env.name())) {
                continue;
            }
            // 预览只展示缺失变量引用的依赖键和字段，按首次出现的顺序去重。
            List<String> fields = AppEnvResolver.referenceParts(env.value()).stream()
                    .map(parts -> String.join(".", parts)).distinct().toList();
            if (!fields.isEmpty()) {
                refs.put(env.name(), fields);
            }
        }
        // 草稿待发标记反映晋级前的状态，不包含本次镜像和绑定变更。
        boolean draftPending = !AppPending.changedFields(target, current).isEmpty();
        return new ServiceChange(key, AppServiceDesired.image(target), AppServiceDesired.image(from),
                List.copyOf(missing), draftPending, refs);
    }

    /** 将显式绑定追加到目标线上配置的副本，返回可用于合并草稿的新增变量。 */
    private static List<Map<String, Object>> mergeBindings(ServiceChange change, List<Map<String, Object>> supplied,
                                                           Map<String, Object> promoted, List<String> problems) {
        String key = change.key();
        Set<String> unresolved = new LinkedHashSet<>(change.missingEnv());
        Map<String, Map<String, Object>> requestedByName = new LinkedHashMap<>();
        for (Map<String, Object> entry : supplied) {
            // 仅接受每个缺失变量的首次绑定，保留提交顺序和原始类型。
            if (entry == null || !(entry.get("name") instanceof String name) || !unresolved.remove(name)) {
                problems.add(key + "：只允许为目标缺少的变量提供一次绑定");
                continue;
            }
            requestedByName.put(name, entry);
        }
        for (String name : unresolved) {
            problems.add(key + "：请填写目标环境变量 " + name);
        }
        if (requestedByName.isEmpty()) {
            return List.of();
        }

        // 规整会根据值识别引用，按变量名核对用户选择的类型，不依赖两份列表的顺序。
        List<Map<String, Object>> additions = AppServiceDesired.normalizeEnv(new ArrayList<>(requestedByName.values()));
        for (Map<String, Object> env : additions) {
            String name = (String) env.get("name");
            String requested = String.valueOf(requestedByName.get(name).getOrDefault("kind", "LITERAL"));
            if (!requested.equalsIgnoreCase(String.valueOf(env.get("kind")))) {
                problems.add(key + "：" + name + " 的值与所选类型不符，依赖引用请填写 ${依赖.字段}");
            }
        }
        appendEnv(promoted, additions);
        // 仅在补充变量后校验去掉灰度块的配置，不用规整结果覆盖历史快照字段。
        // 晋级只更换镜像和新增绑定，此处端口仍是该服务原有的线上端口。
        AppServiceDesired.normalize(AppCanary.without(promoted), Set.of(), AppServiceDesired.nodePort(promoted));
        return additions;
    }

    /** 草稿显式修改的镜像和已有变量优先。只有实际补入新变量才需校验合并后的整份草稿。 */
    private static Map<String, Object> mergeDraft(Map<String, Object> current, Map<String, Object> target,
                                                   Map<String, Object> from, List<Map<String, Object>> additions) {
        Map<String, Object> merged = new LinkedHashMap<>(current);
        if (AppServiceDesired.image(current).equals(AppServiceDesired.image(target))) {
            copyImage(from, merged);
        }
        Set<String> draftNames = names(current);
        List<Map<String, Object>> missing = additions.stream()
                .filter(entry -> !draftNames.contains(entry.get("name"))).toList();
        if (missing.isEmpty()) {
            return merged;
        }
        appendEnv(merged, missing);
        try {
            // 历史端口例外只认当前服务的线上值，草稿自行修改的端口要按现行范围校验。
            AppServiceDesired.normalize(AppCanary.without(merged), AppCopyBindings.retainedResourceSlots(current),
                    AppServiceDesired.nodePort(target));
        } catch (CloudPlatformException conflict) {
            throw new CloudPlatformException(conflict.getCode(), "补入变量与目标草稿冲突：" + conflict.getMsg());
        }
        return merged;
    }

    /** 构建来源跟随镜像一起变更，同一镜像补变量时保留目标已有的追溯信息。 */
    private static void copyImage(Map<String,Object> from, Map<String,Object> to) {
        if (AppServiceDesired.image(from).equals(AppServiceDesired.image(to))) {
            return;
        }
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
