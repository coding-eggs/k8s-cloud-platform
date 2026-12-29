package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import com.coding.platformapi.registry.RegistrySuggestExecutor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;

/**
 * 应用页的「有新版本」提示：对每个已发布服务问一次镜像仓库「线上 tag 之后有没有更晚推送的 tag」。
 *
 * <h3>为什么要有界</h3>
 * 概览接口在发布进行时每几秒轮询一次，而 Harbor 是外部系统（连接 5s + 读 10s 才超时）。
 * 如果每次轮询、每个服务都实打实问一次 Harbor，一个挂掉的 Harbor 会把整个应用页拖死。三层约束：
 * <ol>
 *   <li><b>共享 TTL 缓存</b>的键包括租户、仓库和线上 tag。同一实例内，授权相同的并发轮询共享在途查询。</li>
 *   <li>确认没有更新或仓库调用报错时缓存空串，减少下一次轮询的压力。</li>
 *   <li>超时、中断或停机时只返回已完成的结果，不把没查完的镜像缓存为没有新版本。</li>
 * </ol>
 * 代价是新 tag 最多晚一个 TTL 出现 —— 这是提示不是门禁，手填 tag 与发布都不依赖它。
 *
 * <p>{@link RegistryService#newerTag(String, String, String, Deadline)} 只使用当前租户可见的连接。
 * 缓存键带租户，避免 A 租户缓存下来的结果被 B 租户读到。
 */
@Slf4j
@Component
public class AppImageUpdates {

    /** 缓存存活时间：与镜像补全的缓存同量级（2 分钟） */
    static final Duration TTL = Duration.ofMinutes(2);

    private static final String KEY_PREFIX = "app:newtag:v2:";
    /** 「查过了，没有新版本 / 没查成」的占位值（RedisJsonCache 不缓存 null，也不能让空值与未命中混淆） */
    private static final String NONE = "";

    /**
     * 一个服务线上正在跑的镜像：仓库（不含 tag）+ tag
     *
     * @param imageRepo 镜像仓库
     * @param liveTag 线上镜像标签
     */
    public record Probe(String imageRepo, String liveTag) {
    }

    private final RegistryService registry;
    private final RedisJsonCache cache;
    private final RegistrySuggestExecutor executor;

    public AppImageUpdates(RegistryService registry, RedisJsonCache cache, RegistrySuggestExecutor executor) {
        this.registry = registry;
        this.cache = cache;
        this.executor = executor;
    }

    /**
     * @param probes      服务名 → 线上镜像
     * @param hatTenantId 租户帽（null = 平台管理员）
     * @return 服务名 → 新 tag；没有新版本、不适用或没查成的服务不在结果里。**不抛**。
     */
    public Map<String, String> newTags(Map<String, Probe> probes, String hatTenantId) {
        if (probes == null || probes.isEmpty()) {
            return Map.of();
        }
        // 同一镜像只查一次：缓存键 -> 探针
        Map<String, Probe> byKey = new LinkedHashMap<>();
        Map<String, String> keyOfService = new LinkedHashMap<>();
        for (Map.Entry<String, Probe> e : probes.entrySet()) {
            Probe p = e.getValue();
            if (p == null || p.imageRepo() == null || p.liveTag() == null) {
                continue;
            }
            // 按租户、仓库和线上版本区分缓存。同一租户的多个服务使用相同镜像时共享查询结果。
            String key = KEY_PREFIX + (hatTenantId == null ? "-" : hatTenantId) + ":" + p.imageRepo() + ":" + p.liveTag();
            byKey.putIfAbsent(key, p);
            keyOfService.put(e.getKey(), key);
        }

        Deadline deadline = executor.deadline();
        // 先批量读取已缓存的提示，未命中的镜像共享本次轮询的剩余时间。
        Map<String, String> resolved = new LinkedHashMap<>(
                cache.getMany(byKey.keySet(), new TypeReference<String>() { }));
        Map<String, Callable<List<String>>> tasks = new LinkedHashMap<>();
        byKey.forEach((key, probe) -> {
            if (!resolved.containsKey(key)) {
                tasks.put(key, () -> lookup(probe, hatTenantId, deadline));
            }
        });
        if (!tasks.isEmpty()) {
            // 未完成的键不会出现在结果中，不向本次没有拿到结论的镜像写入两分钟的空缓存。
            Map<String, List<String>> completed = executor.query(hatTenantId, tasks, deadline);
            Map<String, String> toStore = new LinkedHashMap<>();
            completed.forEach((key, tags) -> toStore.put(key, tags.isEmpty() ? NONE : tags.getFirst()));
            resolved.putAll(toStore);
            if (!toStore.isEmpty()) {
                cache.setMany(toStore, TTL);
            }
        }

        Map<String, String> out = new LinkedHashMap<>();
        keyOfService.forEach((service, key) -> {
            String tag = resolved.get(key);
            if (tag != null && !tag.isEmpty()) {
                out.put(service, tag);
            }
        });
        return out;
    }

    /** 普通故障沿用负缓存。取消和超时没有查询结论，由执行器从本批结果中排除。 */
    private List<String> lookup(Probe probe, String tenantId, Deadline deadline) {
        try {
            String tag = registry.newerTag(probe.imageRepo(), probe.liveTag(), tenantId, deadline);
            deadline.check();
            return tag == null ? List.of() : List.of(tag);
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException failure) {
            deadline.check();
            log.warn("新版本提示查询镜像仓库失败，{} 内不再重试，异常类型={}", TTL, failure.getClass().getSimpleName());
            return List.of();
        }
    }
}
