package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.data.mapper.system.PlatformAppCopyMapper;
import com.coding.data.mapper.system.PlatformAppDependencyMapper;
import com.coding.data.mapper.system.PlatformAppServiceMapper;
import com.coding.data.mapper.system.PlatformApplicationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.models.system.PlatformAppCopy;
import com.coding.data.models.system.PlatformAppDependency;
import com.coding.data.models.system.PlatformAppService;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.platformapi.app.AppEnvResolver;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSettings;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.models.AppCopyBindRequest;
import com.coding.platformapi.models.AppCopyStatus;
import com.coding.platformapi.models.AppCopyStatus.Item;
import com.coding.platformapi.models.AppServiceRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 根据复制时保存的来源和字段位置，对照目标应用当前草稿识别尚未绑定的资源。 */
@Service
@RequiredArgsConstructor
public class AppCopyBindings {
    private final PlatformAppCopyMapper copies;
    private final PlatformApplicationMapper apps;
    private final PlatformAppServiceMapper services;
    private final PlatformAppDependencyMapper dependencies;
    private final PlatformMiddlewareInstanceMapper instances;
    private final AppVolumeGuard volumeGuard;

    private static final String PREFIX = "@copy-"; // Invalid Kubernetes resource name, even if sent to another renderer.
    private static final Pattern NAME = Pattern.compile("[a-z0-9](?:[-a-z0-9]*[a-z0-9])?(?:\\.[a-z0-9](?:[-a-z0-9]*[a-z0-9])?)*");
    /**
     * 标识服务内待绑定的资源及所在字段。
     *
     * @param serviceKey 服务键
     * @param path 资源引用字段路径
     * @param kind 资源类型
     * @param logicalName 资源逻辑名称
     */
    record Resource(String serviceKey, String path, String kind, String logicalName) {}
    /**
     * 描述复制时涉及的依赖类型和原使用情况。
     *
     * @param kind 依赖类型
     * @param productType 产品类型
     * @param initiallyUsed 初始配置是否使用此依赖
     */
    record Dependency(String kind, String productType, boolean initiallyUsed) {}
    /**
     * 复制后仍待处理的资源和依赖绑定。
     *
     * @param resources 待绑定资源
     * @param dependencies 复制涉及的依赖
     * @param entryPorts 入口端口
     * @param hostPathChecks 待检查的宿主机路径
     */
    record Pending(Map<String, Resource> resources, Map<String, Dependency> dependencies, Set<String> entryPorts,
                   Set<String> hostPathChecks) {}
    /**
     * 整理后的服务配置、应用设置及待绑定数据。
     *
     * @param services 复制后的服务配置
     * @param settings 应用级设置
     * @param pendingJson 待处理项的 JSON 表示
     */
    public record Prepared(Map<String, Map<String, Object>> services, Map<String, Object> settings, String pendingJson) {}

    /** 准备应用复制所用的依赖绑定。 */
    public Prepared prepare(AppSnapshot snapshot) {
        Map<String, Map<String, Object>> drafts = new LinkedHashMap<>();
        Map<String, Resource> resources = new LinkedHashMap<>();
        Set<String> entryPorts = new HashSet<>();
        Set<String> used = new HashSet<>();
        Set<String> hostPathChecks = new HashSet<>();
        snapshot.services().forEach((key, config) -> {
            Map<String, Object> draft = AppSnapshot.parseMap(AppSnapshot.JSON.writeValueAsString(config));
            draft.remove("nodePort");
            draft.remove("buildSource");
            if (needsEntry(draft)) {
                entryPorts.add(key);
            }
            if (AppServiceDesired.usesRestrictedVolume(draft)) {
                volumeGuard.assertAllowed(draft);
                hostPathChecks.add(key); // 保持已持久化的复制清单字段名兼容
            }
            if (!usesStorageClass(draft)) {
                draft.remove("storageClass");
            }
            // 每个资源引用位置单独生成占位符，原名称和字段路径留在待绑定清单中。
            for (AppCopyResources.Field field : AppCopyResources.fields(draft)) {
                String token = PREFIX + UUID.randomUUID();
                resources.put(token, new Resource(key, field.path(), field.kind(), field.value()));
                field.replace().accept(token);
            }
            used.addAll(AppServiceDesired.references(draft));
            drafts.put(key, draft);
        });
        Map<String, Dependency> slots = new LinkedHashMap<>();
        for (PlatformAppDependency source : snapshot.dependencies()) {
            String product = null;
            if ("MIDDLEWARE".equals(source.getType()) && source.getInstanceId() != null) {
                PlatformMiddlewareInstance instance = instances.selectByPrimaryKey(source.getInstanceId());
                if (instance != null && instance.getDeletedAt() == null) {
                    product = instance.getCode();
                }
            }
            String kind = "EXTERNAL".equals(source.getType()) ? "EXTERNAL" : "DEPENDENCY";
            slots.put(source.getDepKey(), new Dependency(kind, product, used.contains(source.getDepKey())));
        }
        return new Prepared(drafts, new LinkedHashMap<>(snapshot.app()),
                AppSnapshot.JSON.writeValueAsString(new Pending(resources, slots, entryPorts, hostPathChecks)));
    }

    private static Pending metadata(PlatformAppCopy copy) {
        return AppSnapshot.JSON.readValue(copy.getPendingJson(), Pending.class);
    }

    private static boolean needsEntry(Map<String, Object> desired) {
        return AppServiceDesired.EXPOSE_NODEPORT.equals(desired.get("expose"))
                || AppServiceDesired.gatewayProtocol(desired) != null;
    }

    private static boolean missingEntry(Pending pending, String key, Map<String, Object> desired) {
        return pending.entryPorts().contains(key) && needsEntry(desired);
    }

    boolean pendingEntry(String appId, String key, Map<String, Object> before) {
        if (!needsEntry(before)) {
            return false;
        }
        PlatformAppCopy copy = copies.selectByTarget(appId);
        // 根据复制记录和当前暴露配置判断入口是否仍待确认，普通应用无需延后分配。
        return copy != null && missingEntry(metadata(copy), key, before);
    }

    private static boolean usesStorageClass(Map<String, Object> desired) {
        return AppServiceDesired.port(desired) != null && Boolean.TRUE.equals(desired.get("persistenceEnabled"));
    }

    static void discardUnusedStorageSlot(Map<String, Object> desired) {
        if (!usesStorageClass(desired) && desired.get("storageClass") instanceof String name && name.startsWith(PREFIX)) {
            desired.remove("storageClass");
        }
    }

    /** 与服务草稿的版本更新或删除共用事务，清除已处理的复制待办。 */
    void savedService(String appId, String key, boolean entryResolved) {
        // 服务保存后清除该服务的主机路径检查项，入口端口只在确认完成时移除。
        retire(appId, pending -> {
            boolean changed = pending.hostPathChecks().remove(key);
            if (entryResolved && pending.entryPorts().remove(key)) {
                changed = true;
            }
            return changed;
        });
    }

    void releasedServices(String appId, List<String> selected) {
        retire(appId, pending -> pending.hostPathChecks().removeAll(selected));
    }

    /**
     * 解除已记录的依赖关联。
     *
     * @param appId 应用标识
     * @param key 从副本待绑定依赖中移除的依赖键
     */
    @Transactional
    public void forgetDependency(String appId, String key) {
        retire(appId, pending -> pending.dependencies().remove(key) != null);
    }

    /** 首次查询排除无待办的普通应用，需要修改时加锁重读，保留其他服务并发更新的结果。 */
    private void retire(String appId, Predicate<Pending> retire) {
        PlatformAppCopy copy = copies.selectByTarget(appId);
        if (copy == null || !retire.test(metadata(copy))) {
            return;
        }
        // 移除操作会修改传入的待绑定集合。加锁后在最新数据上重做一次，避免覆盖其他服务刚提交的修改。
        PlatformAppCopy locked = copies.selectByTargetForUpdate(appId);
        if (locked == null) {
            return;
        }
        Pending pending = metadata(locked);
        if (retire.test(pending)) {
            copies.updatePending(appId, AppSnapshot.JSON.writeValueAsString(pending));
        }
    }

    static boolean hasUnboundPullSecret(Map<String, Object> desired) {
        return desired.get("imagePullSecrets") instanceof List<?> list
                && list.stream().anyMatch(s -> s instanceof String name && name.startsWith(PREFIX));
    }

    /** 保存、镜像更新与晋级补变量都只允许保留草稿里已有的复制占位符。 */
    public static Set<String> retainedResourceSlots(Map<String, Object> current) {
        return AppCopyResources.fields(current).stream().map(AppCopyResources.Field::value)
                .filter(s -> s.startsWith(PREFIX)).collect(Collectors.toSet());
    }

    /**
     * 查询复制绑定的当前状态。
     *
     * @param appId 应用标识
     * @param tenantId 租户标识
     */
    public AppCopyStatus status(String appId, String tenantId) {
        PlatformApplication app = AppGuard.require(apps, appId, tenantId);
        PlatformAppCopy copy = copies.selectByTarget(appId);
        if (copy == null) {
            return new AppCopyStatus(null, null, List.of());
        }
        // 读取复制时记录的待绑定项，后续以当前服务草稿判断哪些仍然有效。
        Pending pending = metadata(copy);
        // 按目标应用已有的依赖记录识别已绑定项，避免重复提示。
        Set<String> bound = boundKeys(dependencies.selectByApp(appId));
        List<Item> items = new ArrayList<>();
        Set<String> referenced = new HashSet<>();
        for (PlatformAppService row : services.selectByApp(appId)) {
            if (Boolean.TRUE.equals(row.getPendingDelete())) {
                continue;
            }
            Map<String, Object> desired = AppSnapshot.parseMap(row.getDesiredJson());
            String key = row.getServiceKey();
            // 对照当前草稿和已绑定依赖，只列出仍需处理的必填项。
            addRequired(items, key, desired, pending, bound);
            // 汇总环境变量和配置文件中的引用，供后续区分未使用的依赖。
            referenced.addAll(AppServiceDesired.references(desired));
            // 将服务配置中的复核提示和必填绑定项分开收集。
            reminders(items, key, desired);
        }
        pending.dependencies().forEach((name, dep) -> {
            if (!dep.initiallyUsed() && !referenced.contains(name) && !bound.contains(name)) {
                items.add(new Item(AppSettings.KEY, "dependencies." + name, dep.kind(), name, dep.productType(), false, null));
            }
        });
        AppSnapshot.parseMap(app.getSettingsJson()).keySet().forEach(k -> reminder(items, AppSettings.KEY, k, "REVIEW", k));
        return new AppCopyStatus(copy.getSourceAppId(), copy.getSourceReleaseNo(), List.copyOf(items));
    }

    /** 生成带当前版本的服务保存请求，由普通更新流程继续校验组件能力和主机路径权限。 */
    public AppServiceRequest bindRequest(AppCopyBindRequest req, String tenantId) {
        // 在读取复制记录前校验目标应用的租户归属。
        PlatformApplication app = AppGuard.require(apps, req.appId(), tenantId);
        // 按目标应用查找复制来源和待绑定项，普通应用不能通过此入口修改。
        PlatformAppCopy copy = copies.selectByTarget(app.getId());
        // 读取当前服务草稿，已删除或标记待删除的服务不可绑定。
        PlatformAppService row = services.selectByKey(app.getId(), req.serviceKey());
        if (copy == null || row == null || Boolean.TRUE.equals(row.getPendingDelete())) {
            throw error("复制草稿或服务不存在");
        }
        // 按槽位标识查找复制时记录的资源类型，并核对它属于请求指定的服务。
        Resource slot = req.slotId() == null ? null : metadata(copy).resources().get(req.slotId());
        if (slot == null || !slot.serviceKey().equals(req.serviceKey())) {
            throw error("待绑定项已变化，请刷新");
        }
        String name = req.targetValue() == null ? "" : req.targetValue().trim();
        if (name.length() > 253 || !NAME.matcher(name).matches()) {
            throw error("目标资源名称不合法");
        }
        Map<String, Object> desired = AppSnapshot.parseMap(row.getDesiredJson());
        // 在当前草稿中同时匹配槽位、字段路径和资源类型，防止替换已被编辑的引用。
        AppCopyResources.Field field = AppCopyResources.fields(desired).stream().filter(f -> req.slotId().equals(f.value())
                && f.path().equals(req.path()) && f.kind().equals(slot.kind())).findFirst()
                .orElseThrow(() -> error("待绑定项已变化，请刷新"));
        // 只改写匹配到的字段，后续按刚读取的草稿版本保存整个服务。
        field.replace().accept(name);
        AppServiceRequest save = new AppServiceRequest();
        save.setAppId(req.appId());
        save.setServiceKey(req.serviceKey());
        save.setDesired(desired);
        save.setVersion(row.getVersion());
        return save;
    }

    boolean reservedDependency(String appId, String key) {
        PlatformAppCopy copy = copies.selectByTarget(appId);
        return copy != null && metadata(copy).dependencies().containsKey(key) && referencedInDraft(appId, key);
    }

    private boolean referencedInDraft(String appId, String key) {
        return services.selectByApp(appId).stream().filter(s -> !Boolean.TRUE.equals(s.getPendingDelete()))
                .anyMatch(s -> AppServiceDesired.references(AppSnapshot.parseMap(s.getDesiredJson())).contains(key));
    }

    /** 创建或绑定实例前检查依赖类型和产品是否满足复制时保留的引用要求。 */
    void checkDependency(String appId, String key, String type, String product) {
        PlatformAppCopy copy = copies.selectByTarget(appId);
        if (copy == null) {
            return;
        }
        Dependency slot = metadata(copy).dependencies().get(key);
        if (slot == null) {
            return;
        }
        if (slot.initiallyUsed() && !referencedInDraft(appId, key)) {
            return;
        }
        String expected = "EXTERNAL".equals(slot.kind()) ? "EXTERNAL" : "MIDDLEWARE";
        if (!expected.equals(type) || slot.productType() != null && !Objects.equals(slot.productType(), product)) {
            throw error("依赖 " + key + " 需要选择 " + (slot.productType() == null ? expected : slot.productType()));
        }
    }

    Pending pendingForRelease(String appId) {
        PlatformAppCopy copy = copies.selectByTarget(appId);
        return copy == null ? null : metadata(copy);
    }

    List<String> releaseProblems(Pending pending, PlatformApplication app, AppSnapshot next, List<String> selected) {
        if (pending == null || selected.isEmpty()) {
            return List.of();
        }
        Set<String> bound = boundKeys(next.dependencies());
        List<Item> items = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        for (String key : selected) {
            Map<String, Object> desired = next.services().get(key);
            if (desired == null) {
                continue;
            }
            addRequired(items, key, desired, pending, bound);
            try {
                if (pending.hostPathChecks().contains(key)) {
                    volumeGuard.assertAllowed(desired);
                }
            } catch (CloudPlatformException e) {
                problems.add("服务 " + key + "：" + e.getMessage());
            }
        }
        for (Item i : items) {
            problems.add("服务 " + i.serviceKey() + " 的 " + i.path() + " 待配置：" + i.logicalName());
        }
        return problems;
    }

    private static Set<String> boundKeys(List<PlatformAppDependency> deps) {
        return deps.stream().filter(d -> "EXTERNAL".equals(d.getType()) ? d.getExternalJson() != null
                : d.getInstanceId() != null).map(PlatformAppDependency::getDepKey).collect(Collectors.toSet());
    }

    private static void addRequired(List<Item> items, String key, Map<String, Object> desired,
                             Pending pending, Set<String> bound) {
        for (AppCopyResources.Field field : AppCopyResources.fields(desired)) {
            if (!field.value().startsWith(PREFIX)) {
                continue;
            }
            Resource slot = pending.resources().get(field.value());
            String label = slot == null ? field.kind() : slot.logicalName();
            items.add(new Item(key, field.path(), field.kind(), label, null, true, field.value()));
        }
        if (missingEntry(pending, key, desired)) {
            items.add(new Item(key, "expose", "ENTRY_PORT", String.valueOf(desired.get("expose")), null, true, null));
        }
        for (AppEnvResolver.AppEnvRow env : AppServiceDesired.envRows(desired)) {
            dependencyItems(items, key, "env[" + env.name() + "].value", env.value(), pending, bound);
        }
        for (Map<String, String> file : AppServiceDesired.configFiles(desired)) {
            dependencyItems(items, key, "configFiles[" + file.get("path") + "].content", file.get("content"), pending, bound);
        }
    }

    private static void dependencyItems(List<Item> items, String key, String path, String value, Pending pending, Set<String> bound) {
        for (String ref : AppEnvResolver.referencesIn(value)) {
            Dependency dep = pending.dependencies().get(ref);
            if (dep != null && !bound.contains(ref)) {
                items.add(new Item(key, path, dep.kind(), ref, dep.productType(), true, null));
            }
        }
    }

    /** 整理复制后仍需处理的绑定提示。 */
    private static void reminders(List<Item> items, String key, Map<String, Object> desired) {
        if (!AppServiceDesired.image(desired).contains("@sha256:")) {
            reminder(items, key, "imageTag", "IMAGE_TAG", "镜像缺少摘要");
        }
        for (AppEnvResolver.AppEnvRow env : AppServiceDesired.envRows(desired)) {
            if (!"SECRET".equals(env.kind()) && env.value() != null && !AppEnvResolver.stripReferences(env.value()).isEmpty()) {
                reminder(items, key, "env[" + env.name() + "].value", "ENV_LITERAL", env.name());
            }
        }
        for (Map<String, String> f : AppServiceDesired.configFiles(desired)) {
            reminder(items, key, "configFiles[" + f.get("path") + "].content", "CONFIG_FILE", f.get("path"));
        }
        for (String field : List.of("nodeSelector", "tolerations", "affinity", "otel", "metricsEnabled")) {
            if (desired.containsKey(field) && !Boolean.FALSE.equals(desired.get(field))) {
                reminder(items, key, field, "REVIEW", field);
            }
        }
        for (Map<String, Object> volume : AppCopyResources.rows(desired.get("volumes"))) {
            String type = String.valueOf(volume.get("type"));
            if (List.of("hostPath", "nfs", "csi", "projected").contains(type)) {
                reminder(items, key, "volumes[" + volume.get("name") + "]." + type, "REVIEW", type);
            }
        }
    }

    private static void reminder(List<Item> items, String key, String path, String kind, String label) {
        items.add(new Item(key, path, kind, label, null, false, null));
    }

    private static CloudPlatformException error(String message) {
        return new CloudPlatformException(EnumResponseType.ERROR, message);
    }
}
