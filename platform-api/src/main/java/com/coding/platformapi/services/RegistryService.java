package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import com.coding.data.mapper.system.PlatformCredentialMapper;
import com.coding.data.mapper.system.PlatformRegistryProjectMapper;
import com.coding.data.models.system.PlatformCredential;
import com.coding.data.models.system.PlatformRegistryProject;
import com.coding.common.components.cache.RedisJsonCache;
import com.coding.platformapi.credential.CredentialCipher;
import com.coding.platformapi.credential.CredentialSecret;
import com.coding.platformapi.models.RegistryBrowseRequest;
import com.coding.platformapi.models.RegistryConnectionView;
import com.coding.platformapi.models.RegistrySuggestResponse;
import com.coding.platformapi.models.RegistryWarehouseView;
import com.coding.platformapi.outbound.BoundedQueryExecutor.Deadline;
import com.coding.platformapi.registry.BrowseResult;
import com.coding.platformapi.registry.BuiltinRegistry;
import com.coding.platformapi.registry.CredentialRef;
import com.coding.platformapi.registry.HarborInstallLocator;
import com.coding.platformapi.registry.RegistryDialectRegistry;
import com.coding.platformapi.registry.RegistrySuggestExecutor;
import com.coding.platformapi.registry.RegistryTargetResolver;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

/**
 * 镜像仓库的三个只读入口。设计见 docs/development/image-registry.md §9.2。
 *
 * <h3>本类守的三条边界</h3>
 * <ol>
 *   <li><b>出站地址只由来源的 endpoint 拼</b>（或方言自己写死的官方地址）—— 用户输入只用于**匹配**
 *       （{@link RegistryTargetResolver}），绝不参与构造目标地址。</li>
 *   <li><b>带 host 匹配不到就零请求</b> —— 直接返回空，不下沉到方言。
 *       ⚠️ <b>无 host 的输入不适用这条</b>：它要问**全部**来源（聚合，见 {@link #suggest} 的 javadoc）。</li>
 *   <li><b>「有哪些来源」只有 {@link #allSources} 一个真相源</b> —— 内置档与凭据行的分叉只在那里
 *       发生一次，下游只认 {@link Source} 这个形状。</li>
 * </ol>
 *
 * <p>本类**不标审计**：三个入口都是高频只读（补全甚至是每按键一次），逐次写审计等于淹掉审计表，
 * 且它不改任何状态。
 */
@Slf4j
@Service
public class RegistryService {

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final PlatformCredentialMapper mapper;

    /** 镜像项目台账：凭据 → Harbor project（项目级 robot 浏览第一层要用它，见 CredentialRef#project） */
    private final PlatformRegistryProjectMapper projectMapper;

    private final CredentialCipher cipher;

    private final RegistryDialectRegistry dialects;

    private final RedisJsonCache cache;

    /** 镜像补全和应用版本提示共享并发名额，手动浏览仍按指定连接调用。 */
    private final RegistrySuggestExecutor suggestExecutor;

    /**
     * 内置的 Docker Hub 档开不开（{@code platform.registry.dockerhub.enabled}，默认 true）。
     *
     * <p>⚠️ <b>做成构造参数而不是 {@code @Value} 字段</b>：测试里直接 {@code new} 构造
     * （没有 Spring），字段注入会拿到 {@code false} 而把内置档悄悄关掉，症状是「补全没候选」；
     * 而反射塞值又让「这条用例到底开没开内置档」看不出来。写成参数就一目了然。
     */
    private final boolean dockerHubEnabled;

    /** 「Harbor 装在哪些集群、地址是什么」—— 仓库清单要它标 INSTALLED 与 clusterId */
    private final HarborInstallLocator harborInstalls;

    public RegistryService(PlatformCredentialMapper mapper,
                           PlatformRegistryProjectMapper projectMapper,
                           CredentialCipher cipher,
                           RegistryDialectRegistry dialects,
                           RedisJsonCache cache,
                           RegistrySuggestExecutor suggestExecutor,
                           @Value("${platform.registry.dockerhub.enabled:true}") boolean dockerHubEnabled,
                           HarborInstallLocator harborInstalls) {
        this.mapper = mapper;
        this.projectMapper = projectMapper;
        this.cipher = cipher;
        this.dialects = dialects;
        this.cache = cache;
        this.suggestExecutor = suggestExecutor;
        this.dockerHubEnabled = dockerHubEnabled;
        this.harborInstalls = harborInstalls;
    }

    /**
     * 浏览页的连接下拉：**只四个字段**。列的是「本次可用的镜像仓库来源」——
     * 内置档（开关开着才有）+ 启用的镜像仓库凭据。
     */
    public List<RegistryConnectionView> connections() {
        return connections(null);
    }

    /** 可浏览的连接。 */
    public List<RegistryConnectionView> connections(String hatTenantId) {
        return allSources(hatTenantId).stream()
                .map(s -> new RegistryConnectionView(s.id(), s.name(), s.type(), s.endpoint()))
                .toList();
    }

    /**
     * 仓库清单：一个 {@code host[:port]} 一行。
     *
     * <p>起点是 {@link #allSources}（已经过 {@code visibleTo} 过滤、已含内置档），
     * 所以租户天然看不到别人的仓库与平台共享 robot。管理员**额外**看到
     * 「装了 Harbor 但还没同步出任何凭据」的集群 —— 否则管理员没有入口去触发同步。
     */
    public List<RegistryWarehouseView> warehouses(String hatTenantId) {
        Map<String, List<Source>> byHost = new LinkedHashMap<>();
        for (Source s : allSources(hatTenantId)) {
            String key = BuiltinRegistry.DOCKER_HUB.id().equals(s.id())
                    ? BuiltinRegistry.DOCKER_HUB.id()
                    : HarborInstallLocator.hostOf(s.endpoint());
            byHost.computeIfAbsent(key, k -> new ArrayList<>()).add(s);
        }

        Map<String, HarborInstallLocator.InstalledHarbor> installedByHost = new LinkedHashMap<>();
        for (HarborInstallLocator.InstalledHarbor i : harborInstalls.all()) {
            installedByHost.put(i.access().host(), i);
        }
        if (hatTenantId == null) {
            installedByHost.keySet().forEach(h -> byHost.computeIfAbsent(h, k -> new ArrayList<>()));
        }

        // 项目台账：租户只数自己的，管理员数全部
        List<PlatformRegistryProject> projects = projectMapper.selectAll().stream()
                .filter(p -> hatTenantId == null || hatTenantId.equals(p.getTenantId()))
                .toList();

        return byHost.entrySet().stream()
                .map(e -> toWarehouse(e.getKey(), e.getValue(), installedByHost, projects))
                .toList();
    }

    private RegistryWarehouseView toWarehouse(
            String key, List<Source> sources,
            Map<String, HarborInstallLocator.InstalledHarbor> installedByHost,
            List<PlatformRegistryProject> projects) {
        boolean builtin = BuiltinRegistry.DOCKER_HUB.id().equals(key);
        HarborInstallLocator.InstalledHarbor inst = builtin ? null : installedByHost.get(key);
        Source first = sources.isEmpty() ? null : sources.get(0);

        String host = builtin ? BuiltinRegistry.DOCKER_HUB.endpoint() : key;
        String kind = builtin || (first != null && "DOCKERHUB".equals(first.type()))
                ? "DOCKER" : "HARBOR";
        boolean managed = inst != null || sources.stream().anyMatch(Source::managed);
        String origin = builtin ? "BUILTIN" : (managed ? "INSTALLED" : "CREDENTIAL");
        // 平台 Harbor 全局只有一个，**用 host 区分就够了** —— 名字里再带集群名只会把行撑长
        String displayName = builtin ? BuiltinRegistry.DOCKER_HUB.displayName()
                : inst != null ? "Harbor" : host;
        int projectCount = (int) projects.stream()
                .filter(p -> key.equalsIgnoreCase(HarborInstallLocator.hostOf(p.getHost())))
                .count();
        // connectionCount：没有凭据行的不计（内置档恒 0）
        HarborInstallLocator.Gate gate = inst != null ? harborInstalls.gate(inst.clusterId())
                : managed ? HarborInstallLocator.Gate.MISSING : HarborInstallLocator.Gate.CLEAR;
        String message = gate.issue() != null ? gate.issue() : sources.stream()
                .map(Source::verifyError).filter(Objects::nonNull).findFirst().orElse(null);
        return new RegistryWarehouseView(key, host, kind, origin, displayName,
                inst == null ? null : inst.clusterId(),
                inst == null ? null : inst.exposeMode(),
                sources.size(), projectCount,
                message == null ? "OK" : "ERROR", message, gate.issue(), gate.warning());
    }

    /**
     * 补全。
     *
     * <h4>匹配模型（S3.1 的契约在这里被反转）</h4>
     * <ul>
     *   <li><b>带 host</b> → 只问匹配上的那一个来源（匹配不上则零请求）；</li>
     *   <li><b>不带 host</b>（{@code nginx} / {@code myteam/app}）→ <b>所有来源都问</b>，
     *       结果按来源名排序后合并。</li>
     * </ul>
     * S3.1 时无 host 一律返回空，因为当时只有 Harbor 一档、无法确定该归哪条连接 ——
     * 结论没错，但代价是 Docker Hub 档只能在用户手打 {@code docker.io/} 时生效，等于白做。
     * 聚合把「猜哪条」换成「都给」，那个只能猜的歧义就没有了。
     */
    public RegistrySuggestResponse suggest(String imagePrefix) {
        return suggest(imagePrefix, null);
    }

    /** 镜像候选值。 */
    public RegistrySuggestResponse suggest(String imagePrefix, String hatTenantId) {
        if (!StringUtils.hasText(imagePrefix)) {
            return new RegistrySuggestResponse(List.of());
        }
        String prefix = imagePrefix.trim();
        // 加载可见来源、受管仓库预检和候选查询共用截止时间。超时不记为没有配置仓库。
        Deadline deadline = suggestExecutor.deadline();
        List<Source> sources = suggestExecutor.prepare(deadline, () -> allSources(hatTenantId), null);
        if (sources == null) {
            return new RegistrySuggestResponse(List.of());
        }
        if (sources.isEmpty()) {
            // ⚠️ 这条以前是**静默**的：「一个来源都没有」与「有来源但对端没回应」在日志里
            // 长得一模一样（后者至少还有 WARN），排查时只能去查库 —— 2026-10-14 真发生过。
            // 只在真的零来源时记：内置档默认开着，所以它只在被显式关掉且没有凭据时出现。
            log.info("镜像补全：当前没有任何镜像仓库来源"
                    + "（内置 Docker Hub 被 platform.registry.dockerhub.enabled 关掉，"
                    + "且没有启用的镜像仓库凭据）");
            return new RegistrySuggestResponse(List.of());
        }

        List<Source> targets = pickTargets(prefix, sources);
        if (targets.isEmpty()) {
            return new RegistrySuggestResponse(List.of());
        }
        // 保持按连接名合并的顺序。每条候选通过查询键找到来源，超时不会导致来源错位。
        List<Source> ordered = targets.stream().sorted(Comparator.comparing(Source::name,
                Comparator.nullsLast(Comparator.naturalOrder()))).toList();
        Map<String, FutureTask<Boolean>> readiness = new LinkedHashMap<>();
        Map<String, Callable<List<String>>> tasks = new LinkedHashMap<>();
        Map<String, Callable<List<String>>> sameEndpoint = new LinkedHashMap<>();
        for (Source source : ordered) {
            // 先给不同端点各一次机会，避免同一慢 Harbor 的多个项目等待预检，占满所有名额。
            boolean shared = source.managed() && readiness.containsKey(source.endpoint());
            FutureTask<Boolean> check = source.managed() ? readiness.computeIfAbsent(source.endpoint(),
                    endpoint -> new FutureTask<>(() -> harborInstalls.endpointIssue(endpoint, true) == null)) : null;
            String key = suggestionKey(source, prefix);
            Map<String, Callable<List<String>>> group = shared ? sameEndpoint : tasks;
            group.put(key, () -> cachedSuggest(source, prefix, key, check, deadline));
        }
        tasks.putAll(sameEndpoint);
        // 只等待剩余预算，保留其他来源已完成的结果。
        Map<String, List<String>> results = suggestExecutor.query(hatTenantId, tasks, deadline);
        List<RegistrySuggestResponse.Item> items = new ArrayList<>();
        for (Source source : ordered) {
            for (String value : results.getOrDefault(suggestionKey(source, prefix), List.of())) {
                items.add(RegistrySuggestResponse.Item.fromReference(value, source.name()));
            }
        }
        return new RegistrySuggestResponse(items);
    }

    private static String suggestionKey(Source source, String prefix) {
        return "registry:suggest:v2:" + source.id() + ":" + prefix;
    }

    /**
     * 挑本次参与补全的来源。
     *
     * <p>⚠️ <b>带 host 且匹配不上时返回空列表 = 零请求</b>：
     * 用户输入里的 host 只用于匹配，**绝不参与构造目标地址**。
     */
    private List<Source> pickTargets(String prefix, List<Source> sources) {
        if (RegistryTargetResolver.hostOf(prefix).isEmpty()) {
            return sources;                               // 无 host：全给（聚合的意义所在）
        }
        CredentialRef hit = RegistryTargetResolver.match(prefix,
                sources.stream().map(Source::plainRef).toList());
        if (hit == null) {
            return List.of();
        }
        // 匹配层用 id 回报命中。内置档的 id 是合成值（builtin:dockerhub），与凭据 id 不会撞
        return sources.stream().filter(s -> s.id().equals(hit.id())).toList();
    }

    /**
     * 单个来源：解密 → 方言 → 缓存。
     *
     * <p>⚠️ <b>只解密参与本次查询的那一个</b> —— S3.1 终审修过一次放大效应：
     * 以前在每次 suggest（每按键一次）里解密**全部**凭据，任何一条密文解不开
     * （例如主密钥换过）就让**所有人**的补全全挂。现在解不开只会让那一个没候选，
     * 而聚合之后这一点更重要：一个坏来源不该拖垮别人的候选。
     *
     * <p>⚠️ key 传的是**逻辑键**：{@code RedisJsonCache} 自己会加 {@code platform:cache:} 前缀，
     * 这里再带一次就会变成双前缀 —— 缓存永不命中，而且没人看得出来。
     */
    private List<String> cachedSuggest(Source source, String prefix, String key,
                                       FutureTask<Boolean> readiness, Deadline deadline)
            throws InterruptedException, ExecutionException {
        deadline.check();
        if (readiness != null) {
            // 只有第一个使用该端点的任务执行预检，后续任务读取同一次结果。
            readiness.run();
            if (!readiness.get()) {
                return List.of();
            }
        }
        deadline.check();
        // 通过期限检查后才解析本次请求需要的连接凭据。
        CredentialRef cred = toRef(source);
        return cache.get(key, Duration.ofMinutes(2), new TypeReference<>() { }, () -> {
            // 查缓存和访问仓库都可能耗尽预算。迟到的空结果不能写入共享缓存。
            deadline.check();
            // 未命中时按仓库类型选择候选查询方式，使用当前连接和输入前缀。
            List<String> values = dialects.of(cred.type()).suggest(cred, prefix);
            // 写回前再次检查期限，避免过期请求产生的结果进入共享缓存。
            deadline.check();
            return values;
        });
    }

    /** 新版本提示最多换几条连接重试（同 host 的连接通常只有租户自己的 robot + 手工连接，很少超过 2 条） */
    private static final int NEWER_TAG_MAX_ATTEMPTS = 3;

    /**
     * 应用发布的「新版本提示」：{@code imageRepo}（不含 tag）里有没有比 {@code liveTag} 更晚推送的 tag。
     *
     * <p>只用调用者**可见**的连接（{@link #allSources} 已过租户帽，与浏览同一套可见性）；
     * 项目级 robot 只问它自己的项目 —— 租户不会借别人的 robot，也不会越过自己的项目。
     * 没有 host（隐式 Docker Hub）、host 匹配不上、方言不给推送时间（非 Harbor）：返回 null 且零请求。
     * 候选连接按「项目绑定的优先」排序，前一条失败才换下一条；全部失败则**抛**最后一个异常，
     * 让调用方把「没查成」和「没有新版本」分开（见 AppImageUpdates）。
     *
     * @return 新 tag；没有更新、无法比较或不适用时为 null
     */
    public String newerTag(String imageRepo, String liveTag, String hatTenantId) {
        // 为本轮新版本查询创建统一截止时间，切换连接时不重新计时。
        return newerTag(imageRepo, liveTag, hatTenantId, suggestExecutor.deadline());
    }

    /** 同一批新版本提示沿用调用方的截止时间，不能每换一条连接就重新计时。 */
    String newerTag(String imageRepo, String liveTag, String hatTenantId, Deadline deadline) {
        deadline.check();
        if (!StringUtils.hasText(imageRepo) || !StringUtils.hasText(liveTag)
                || RegistryTargetResolver.hostOf(imageRepo).isEmpty()) {
            return null;
        }
        String path = imageRepo.trim();
        int slash = path.indexOf('/');
        String repository = slash < 0 ? "" : path.substring(slash + 1);
        int second = repository.indexOf('/');
        String imageProject = second < 0 ? "" : repository.substring(0, second);

        List<Source> candidates = allSources(hatTenantId).stream()
                .filter(s -> RegistryTargetResolver.match(path, List.of(s.plainRef())) != null)
                // 项目级 robot：只对它自己的项目有意义
                .filter(s -> !StringUtils.hasText(s.project()) || s.project().equals(imageProject))
                .sorted(Comparator.comparing((Source s) -> !StringUtils.hasText(s.project())))
                .limit(NEWER_TAG_MAX_ATTEMPTS)
                .toList();
        RuntimeException last = null;
        for (Source s : candidates) {
            // 取消后停止切换凭据，普通仓库错误仍按原顺序尝试其余可见连接。
            deadline.check();
            try {
                // 查询成功但没有更新时直接返回 null，只有普通连接错误才改用下一条凭据。
                return queryNewerTag(s, repository, liveTag, deadline);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (RuntimeException failure) {
                deadline.check();
                last = failure;
            }
        }
        if (last != null) {
            throw last;
        }
        return null;
    }

    /** 托管仓库的就绪检查可能耗尽剩余时间，检查返回后要再次确认能否访问镜像仓库。 */
    private String queryNewerTag(Source source, String repository, String liveTag, Deadline deadline) {
        if (source.managed()) {
            harborInstalls.requireEndpoint(source.endpoint());
        }
        deadline.check();
        return dialects.of(source.type()).newerTag(toRef(source), repository, liveTag).orElse(null);
    }

    /** 浏览。**不吞错** —— 用户在页面上主动点了一层，失败要说。 */
    public BrowseResult browse(RegistryBrowseRequest req) {
        return browse(req, null);
    }

    /** 浏览一层。 */
    public BrowseResult browse(RegistryBrowseRequest req, String hatTenantId) {
        // ⚠️ 在 allSources() 里找，**不是** mapper.selectById —— 内置档没有凭据行，
        // 它是用合成 id（builtin:dockerhub）从下拉里点进来的
        List<Source> sources = allSources(hatTenantId);
        Source source = sources.stream()
                .filter(s -> s.id().equals(req.getCredentialId()))
                .findFirst()
                .orElseThrow(() -> new CloudPlatformException(EnumResponseType.CREDENTIAL_NOT_EXIST,
                        "镜像仓库连接不存在或已停用"));
        if (source.managed()) {
            harborInstalls.requireEndpoint(source.endpoint());
        }
        List<String> path = req.getPath() == null ? List.of() : req.getPath();
        // 按来源类型选择浏览实现，仅为已选来源还原连接凭据。
        BrowseResult result = dialects.of(source.type()).browse(toRef(source), path);
        // Harbor 的**根层**要补两类项目，否则看不见也点不进去：
        //   1. 平台公共项目（platform + 各上游）—— 项目级 robot 的 /projects 只回它自己那一个；
        //   2. **各租户自己的项目** —— 同理，平台 robot 没有别家项目的权限。
        if (path.isEmpty() && "HARBOR".equalsIgnoreCase(source.type())) {
            // 先补充公共项目，再合并当前身份可见的租户项目，避免项目级账号漏列根目录。
            result = withTenantProjects(withPublicProjects(result), sources);
        }
        return result;
    }

    /**
     * 把**当前调用者可见的**租户项目并进根层。
     *
     * <p>可见性直接借 {@link #allSources}（已过 {@code visibleTo}）：租户只看得到自己的，
     * 管理员看全量。每行的名字就是它的 Harbor project，前端据此换成**那个项目自己的 robot**
     * 再往里翻 —— 平台 robot 点不进别人的项目。
     */
    private static BrowseResult withTenantProjects(BrowseResult result, List<Source> sources) {
        Map<String, BrowseResult.Node> byName = new LinkedHashMap<>();
        for (BrowseResult.Node n : result.children()) {
            byName.put(n.name(), n);
        }
        for (Source s : sources) {
            String project = s.project();
            if (!"HARBOR".equalsIgnoreCase(s.type()) || project == null || project.isBlank()) {
                continue;
            }
            // 已经在里的（公开读那批）不覆盖
            byName.putIfAbsent(project, new BrowseResult.Node(project, true, null, List.of(), "租户"));
        }
        return new BrowseResult(result.breadcrumb(), new ArrayList<>(byName.values()));
    }

    /** 平台公开读项目的归属标记（前端据此在浏览列表里打 tag） */
    static final String PUBLIC_BADGE = "公开读";

    /**
     * 把平台公共项目并进根层（去重；它们由 {@code ensurePlatformPublic} 保证存在且公开读）。
     *
     * <p>**归属标记在这里打**：这批项目是平台并进去的，不是 Harbor 回的，
     * 别处没有信息能判断某个项目是不是公开读。已经在列表里的同名项（例如平台 robot
     * 自己的 {@code platform} 项目）也要**改标**成公开读 —— 它本来就是。
     */
    private static BrowseResult withPublicProjects(BrowseResult result) {
        Map<String, BrowseResult.Node> byName = new LinkedHashMap<>();
        for (BrowseResult.Node n : result.children()) {
            byName.put(n.name(), n);
        }
        for (String project : HarborRegistryService.publicProjectNames()) {
            BrowseResult.Node existing = byName.get(project);
            byName.put(project, new BrowseResult.Node(project,
                    existing == null || existing.hasChildren(),
                    existing == null ? null : existing.copyText(),
                    existing == null ? List.of() : existing.details(),
                    PUBLIC_BADGE));
        }
        return new BrowseResult(result.breadcrumb(), new ArrayList<>(byName.values()));
    }

    /**
     * 本次补全 / 浏览要问的**全部来源**。
     *
     * <p>⚠️ <b>这是「有哪些来源」的唯一真相源</b> —— 内置档与凭据行的分叉只在这里发生一次，
     * 下游（聚合 / 并发 / 排序 / 候选带来源名 / 浏览）只认 {@link Source} 这个形状，
     * 不需要知道有「内置」这回事。散成两处就是第二个真相源
     * （S3.1 终审删掉 {@code REGISTRY_TYPES} 时反对的那个形状）。
     */
    private List<Source> allSources(String hatTenantId) {
        List<Source> out = new ArrayList<>();
        if (dockerHubEnabled) {
            out.add(Source.builtin(BuiltinRegistry.DOCKER_HUB));
        }
        // 凭据表里启用的镜像仓库行。**不解密** —— 明文只在真正要用时（toRef）才解。
        // 租户帽下只给自己的那些 —— 见 CredentialService.visibleTo
        Map<String, String> projectByCredential = projectByCredential();
        mapper.selectAll().stream()
                .filter(c -> isRegistry(c) && enabled(c))
                .filter(c -> CredentialService.visibleTo(c, hatTenantId))
                .map(c -> Source.from(c, projectByCredential.get(c.getId())))
                .forEach(out::add);
        return out;
    }

    /**
     * 一个镜像仓库**来源** —— 内置档，或者一行凭据。
     *
     * @param id 来源标识
     * @param name 来源名称
     * @param type 仓库类型
     * @param endpoint 仓库地址
     * @param ciphertext 凭据行的密文；**内置档恒为 null**（它没有凭据可言）
     * @param project 仓库项目
     * @param verifyError 验证错误信息
     * @param managed 是否由平台管理
     */
    private record Source(String id, String name, String type, String endpoint, String ciphertext,
                          /** 凭据归属的 Harbor project（平台建的租户项目才有；手工连接为 null） */
                          String project,
                          /** 上次测试连接的失败原因；成功或内置档为 null（仓库清单的健康判定要用） */
                          String verifyError, boolean managed) {

        static Source builtin(BuiltinRegistry b) {
            return new Source(b.id(), b.displayName(), b.type(), b.endpoint(), null, null, null, false);
        }

        static Source from(PlatformCredential c, String project) {
            return new Source(c.getId(), c.getName(), c.getType(), c.getEndpoint(),
                    c.getSecretEncrypted(), project, c.getLastVerifyError(), "HARBOR".equals(c.getSource()));
        }

        /** 只带匹配需要的字段（id / name / type / endpoint）的轻量 ref，**不含明文**。 */
        CredentialRef plainRef() {
            return new CredentialRef(id, name, type, endpoint, null, null, project);
        }
    }

    /** credentialId → Harbor project（镜像项目台账）。读不到按「无归属」处理，不影响其它来源 */
    private Map<String, String> projectByCredential() {
        try {
            Map<String, String> out = new LinkedHashMap<>();
            for (PlatformRegistryProject p : projectMapper.selectAll()) {
                if (p.getCredentialId() != null && p.getProjectName() != null) {
                    out.put(p.getCredentialId(), p.getProjectName());
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("读取镜像项目台账失败，仓库浏览改用客户端可见的项目列表", FailureDiagnostics.diagnostic(e));
            return Map.of();
        }
    }

    /**
     * 来源 → 带明文的 ref。
     *
     * <p>⚠️ <b>没有密文的来源有两个</b>：内置档，以及匿名的凭据行（{@code auth_type=NONE}）。
     * 两者都必须容忍 —— 否则「只允许匿名」的 Docker Hub 在补全与浏览上**整条死掉**，
     * 而补全那条还是**静默**的（异常被执行器吞成空列表，只剩一条 WARN）。2026-10-14 真发生过。
     */
    private CredentialRef toRef(Source source) {
        if (!StringUtils.hasText(source.ciphertext())) {
            return new CredentialRef(source.id(), source.name(), source.type(), source.endpoint(),
                    null, null, source.project());
        }
        // 仅在使用带密文的来源时解密，再从保存的结构中取出账号和凭据。
        CredentialSecret s = fromJson(cipher.decrypt(source.ciphertext()));
        return new CredentialRef(source.id(), source.name(), source.type(), source.endpoint(),
                s.getUsername(), s.getSecret(), source.project());
    }

    /**
     * 是不是一个镜像仓库类的凭据行。
     *
     * <p>⚠️ **问分派表，不自己维护一份 type 清单** —— 手写清单是第二个真相源，
     * 加一档时忘了改它会「全测绿但新档静默失效」。见 {@link RegistryDialectRegistry#supports}。
     *
     * <p>⚠️ 2026-10-15 起**不再排掉内置档的 type**：Docker Hub 现在可以同时有内置档（匿名、公共）
     * 与凭据行（带 PAT、只答"我名下"），两者答的东西不同，所以并存不是重复而是各答一半。
     * 「谁答什么」由方言按这条 ref **有没有凭据**判（见 {@code DockerHubDialect}）。
     */
    private boolean isRegistry(PlatformCredential c) {
        return dialects.supports(c.getType());
    }

    private static boolean enabled(PlatformCredential c) {
        return c.getEnabled() != null && c.getEnabled() == 1;
    }

    private static CredentialSecret fromJson(String json) {
        try {
            return JSON.readValue(json, CredentialSecret.class);
        } catch (Exception e) {
            throw new CloudPlatformException(EnumResponseType.CREDENTIAL_CIPHERTEXT_INVALID,
                    "凭据内容无法解析（密文损坏或主密钥与写入时不一致）");
        }
    }
}
