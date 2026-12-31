package com.coding.platformapi.registry;

import com.coding.platformapi.registry.BrowseFormat.TagInfo;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriUtils;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Harbor 方言。设计见 docs/development/image-registry.md §9.2。
 *
 * <p><b>走 Harbor 自己的 REST API</b>，不走 Docker Registry V2 的 {@code _catalog} ——
 * Harbor 默认关闭 catalog，且它的权限模型在自己的 API 里（分析文档 §7.5）。
 *
 * <p>本类里凡是**不掺 IO** 的部分都是 {@code static} 且可单测（照 {@code CredentialProbe} 的样子）：
 * 输入切分、URL 构造、响应映射、面包屑。发请求那一层在 {@link RegistryHttpClient}。
 */
@Slf4j
@Component
public class HarborDialect implements RegistryDialect {

    static final int PAGE_SIZE = 100;

    private static final JsonMapper JSON = JsonMapper.builder().build();

    private final RegistryHttpClient http;

    public HarborDialect(RegistryHttpClient http) {
        this.http = http;
    }

    /** 标识当前镜像仓库方言。 */
    @Override
    public String type() {
        return "HARBOR";
    }

    /** 列出该仓库支持的认证方式。 */
    @Override
    public Set<String> authTypes() {
        // 公共 Harbor project 是真实场景，所以匿名也允许
        return Set.of("BASIC", "NONE");
    }

    /** 定义仓库连接探测所用的请求。 */
    @Override
    public ProbeSpec probeSpec(CredentialRef cred) {
        // `/v2/` 是 OCI 规范的一部分，所有 registry 都实现 —— 从 CredentialProbe.registryProbeUrl 原样搬过来。
        // 404 的文案对 Harbor 是「这不是个 registry」
        return new ProbeSpec(base(cred) + "/v2/",
                "地址不对：该地址不是 registry（/v2/ 不存在）");
    }

    // ==================== 两个动作 ====================

    /** 生成 Harbor 仓库或标签补全候选。 */
    @Override
    public List<String> suggest(CredentialRef cred, String imagePrefix) {
        // 补全**静默降级**：任何失败都退回空候选，绝不弹错、绝不阻塞输入
        try {
            String p = imagePrefix == null ? "" : imagePrefix.trim();

            // ⚠️ 输入**不以本连接的 host 开头** = 用户没打 host（隐式 Docker Hub 写法）。
            // 聚合之后这里只可能是「没打 host」：打了别家 host 时 RegistryService 根本不会轮到本连接
            // （带 host 只问匹配上的那一条）。所以这里走全局关键词搜索，
            // 让用户在 Harbor 里也能补出候选 —— 这正是聚合要买的东西。
            if (!p.toLowerCase(Locale.ROOT)
                    .startsWith(RegistryTargetResolver.normalizeEndpoint(cred.endpoint()))) {
                String term = globalSearchTermOf(p);
                if (term.isEmpty()) {
                    return List.of();
                }
                // 候选串**必须带 host**（Harbor 的镜像引用不带 host 没法拉），与 Docker Hub 档相反
                return parseSearchHits(http.get(cred, searchUrl(cred, term))).stream()
                        .filter(h -> h.contains("/"))
                        .map(h -> host(cred) + "/" + h)
                        .toList();
            }

            String tagPrefix = tagPrefixOf(imagePrefix);
            List<String> segs = segmentsOf(imagePrefix, cred.endpoint());

            if (tagPrefix != null) {
                // 已进入某仓库 → 补 tag。段不足 2（还没写全 project/repo）时给不出候选。
                if (segs.size() < 2) {
                    return List.of();
                }
                String project = segs.get(0);
                // ⚠️ 最后一段上还挂着 `:tag`（segmentsOf 只按 `/` 切），拼 repo 前必须剥掉 ——
                // 否则请求会打到 `/repositories/app:1/artifacts`，真实 Harbor 回 404，
                // 而补全是静默降级 → tag 补全**恒返回空且无声**。
                List<String> rest = new ArrayList<>(segs.subList(1, segs.size()));
                int last = rest.size() - 1;
                String tail = rest.get(last);
                int colon = tail.indexOf(':');
                if (colon >= 0) {
                    rest.set(last, tail.substring(0, colon));
                }
                String repo = String.join("/", rest);
                // 从目标项目下的完整仓库路径读取制品，按标签前缀生成候选引用。
                List<TagInfo> tags = parseArtifacts(http.get(cred, artifactsUrl(cred, project, repo)));
                String prefix = tagPrefix.toLowerCase();
                return tagCandidates(cred, project, repo,
                        tags.stream().filter(t -> t.name().toLowerCase(Locale.ROOT).startsWith(prefix))
                            .map(TagInfo::reference).toList());
            }

            // 还没进仓库 → 补仓库，只认「host 之后正好一段」的形态
            String term = searchTermOf(imagePrefix, cred.endpoint());
            if (term == null || term.isEmpty()) {
                return List.of();
            }
            // 仓库名尚未确定时走搜索接口，后续只保留带项目路径的结果。
            List<String> hits = parseSearchHits(http.get(cred, searchUrl(cred, term)));
            // Harbor 的命中形如 proj/repo；投影成用户输入框里的完整串时，把 proj 提出来
            return hits.stream()
                    .filter(h -> h.contains("/"))
                    .map(h -> host(cred) + "/" + h)
                    .toList();
        } catch (Exception e) {
            log.warn("Harbor 镜像候选查询失败，按空结果处理，异常类型={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 按给定条件浏览镜像仓库。 */
    @Override
    public BrowseResult browse(CredentialRef cred, List<String> path) {
        // 浏览**不吞错**：用户在页面上主动点了一层，什么都不说等于页面坏了
        if (path == null || path.isEmpty()) {
            // ⚠️ 平台建的 robot 是**项目级**的：只有该 project 的 repository 权限，没有列出全部
            // project 的权限 —— 去调 GET /projects 会被 Harbor 拒成 403，页面上就是
            // 「凭据不通过，或该凭据无权访问此仓库」（2026-10-27 用户撞到）。
            // 归属已知（台账里有这条凭据对应的 project）就直接给它自己那个，不发请求也点得进去。
            if (cred.project() != null && !cred.project().isBlank()) {
                return mapProjects(cred, List.of(cred.project()), "租户");
            }
            // 没有关联固定项目的凭据才查询 Harbor 项目列表。
            return mapProjects(cred, parseProjectNames(http.get(cred, projectsUrl(cred))));
        }
        if (path.size() == 1) {
            String project = path.get(0);
            // 按当前项目列出仓库，解析时去掉已在路径中出现的项目名前缀。
            List<String> repos = parseRepositoryNames(
                    http.get(cred, repositoriesUrl(cred, project)), project);
            return mapRepositories(cred, path, repos);
        }
        if (path.size() == 2) {
            // 用项目和仓库路径查询制品，将标签和摘要转换为可浏览的叶子节点。
            return mapArtifacts(cred, path, parseArtifacts(
                    http.get(cred, artifactsUrl(cred, path.get(0), path.get(1)))));
        }
        return new BrowseResult(List.of(), List.of());
    }

    // ==================== 新版本提示 ====================

    /**
     * 一个 artifact 的全部 tag 与推送时间（只给新版本判断用；{@link #parseArtifacts} 只取 tags[0]，
     * 在「同一个 artifact 挂着 latest 和 1.1.0」时会丢信息）。
     *
     * @param tags 镜像标签集合
     * @param pushedAt 推送时间
     * @param digest 镜像摘要
     */
    public record Pushed(List<String> tags, Instant pushedAt, String digest) {
    }

    /** 从仓库标签中选择较新的版本。 */
    @Override
    public Optional<String> newerTag(CredentialRef cred, String repository, String liveTag) {
        int slash = repository == null ? -1 : repository.indexOf('/');
        if (slash <= 0 || slash == repository.length() - 1 || liveTag == null || liveTag.isBlank()) {
            return Optional.empty();   // 不是 project/repo 形态：不是 Harbor 路径
        }
        String json = http.get(cred, artifactsNewestUrl(cred, repository.substring(0, slash),
                repository.substring(slash + 1)));
        // 将分页是否已满传给版本比较，满页未找到线上版本时仍可能存在更早的记录。
        return Optional.ofNullable(newerTagOf(parsePushed(json), liveTag, pageIsFull(json)));
    }

    /** 这一页是不是满的（满 = 可能还有更旧的 artifact 没取回来，线上 tag 找不到不代表它不存在）。 */
    static boolean pageIsFull(String json) {
        try {
            return JSON.readTree(json).size() >= PAGE_SIZE;
        } catch (Exception e) {
            return false;
        }
    }

    /** 推送时间倒序：仓库 tag 超过一页（100）时，最新的也一定在第一页里。 */
    public static String artifactsNewestUrl(CredentialRef c, String project, String repository) {
        return artifactsUrl(c, project, repository) + "&sort=-push_time";
    }

    /** 解析失败 / 没有 tag / 推送时间缺失或不可解析的行都丢掉（无法参与「谁更新」的比较）。 */
    public static List<Pushed> parsePushed(String json) {
        try {
            HarborArtifact[] arr = JSON.readValue(json, HarborArtifact[].class);
            // 单条推送时间无效时跳过该制品，响应结构损坏仍按整批失败处理。
            return collectPushed(arr);
        } catch (Exception e) {
            log.warn("解析 Harbor artifacts 响应失败，按空处理，异常类型={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 按 Harbor 返回顺序保留带标签且推送时间可解析的制品。 */
    private static List<Pushed> collectPushed(HarborArtifact[] arr) {
        List<Pushed> out = new ArrayList<>();
        for (HarborArtifact a : arr) {
            if (a.tags == null || a.tags.length == 0 || a.push_time == null) {
                continue;
            }
            Instant at;
            try {
                at = Instant.parse(a.push_time);
            } catch (DateTimeParseException e) {
                continue;
            }
            List<String> names = Arrays.stream(a.tags).map(t -> t.name)
                    .filter(Objects::nonNull).toList();
            if (!names.isEmpty()) {
                out.add(new Pushed(names, at, a.digest));
            }
        }
        return out;
    }

    /**
     * 「更新」的定义：**推送时间严格晚于线上 tag 那次推送**的 artifact 里，推得最晚的那个。
     *
     * <ul>
     *   <li>不比 tag 字面顺序 —— {@code 1.10.0} 排在 {@code 1.9.0} 前，{@code latest} 没有顺序；</li>
     *   <li>线上 tag 找不到：页没满 = 已被删，无法比较，不提示；页满（100）= 多半是太旧而不在这一页，
     *       提示最新那个；</li>
     *   <li>该 artifact 同时挂着多个 tag 时，优先给不是 {@code latest} 的那个（latest 会移动，
     *       发出去就不可复现），只有 {@code latest} 时才给它；</li>
     *   <li>线上跑的是移动别名（如 {@code latest}）时，别名被新推送「抢走」后，线上 tag 指向的
     *       就是最新那个 artifact，于是不提示 —— 这是该写法固有的限制。</li>
     * </ul>
     */
    public static String newerTagOf(List<Pushed> artifacts, String liveTag) {
        return newerTagOf(artifacts, liveTag, false);
    }

    /**
     * 按推送时间比较当前页制品与线上版本，选择可提示的更新标签。
     *
     * @param artifacts 当前页可用于比较的制品及其推送时间、标签和摘要
     * @param liveTag 线上标签引用，含 {@code @} 时按摘要定位制品
     * @param pageFull 本页是否已满。找不到线上版本时，仅在满页的情况下仍尝试提示本页最新制品
     */
    public static String newerTagOf(List<Pushed> artifacts, String liveTag, boolean pageFull) {
        // 引用中带 @ 时按摘要定位线上制品，避免同名标签被重新推送后误判线上版本。
        int at = liveTag.indexOf('@');
        Instant live = artifacts.stream()
                .filter(a -> at < 0 ? a.tags().contains(liveTag) : liveTag.substring(at + 1).equals(a.digest()))
                .map(Pushed::pushedAt).max(Comparator.naturalOrder()).orElse(null);
        if (live == null && !pageFull) {
            return null;
        }
        Pushed latest = artifacts.stream()
                .max(Comparator.comparing(Pushed::pushedAt)).orElse(null);
        if (latest == null || (live != null && !latest.pushedAt().isAfter(live))) {
            return null;
        }
        // 从最新制品的多个标签中选一个，连同摘要返回以区分同名标签的不同版本。
        return BrowseFormat.tagReference(pickTag(latest.tags()), latest.digest());
    }

    private static final Pattern SEMVER_LIKE =
            Pattern.compile("^v?[0-9]+(\\.[0-9]+)+.*");

    /**
     * 同一 artifact 挂多个 tag 时确定性地选一个：非 latest 优先；其中类 semver 的优先，
     * 再取最长的（1.4.3 比 1.4 具体），最后按字典序。Harbor 返回的 tag 顺序不保证稳定。
     */
    static String pickTag(List<String> tags) {
        return tags.stream()
                .sorted(Comparator
                        .comparing((String t) -> "latest".equalsIgnoreCase(t))
                        .thenComparing(t -> !SEMVER_LIKE.matcher(t).matches())
                        .thenComparing(Comparator.comparingInt(String::length).reversed())
                        .thenComparing(Comparator.naturalOrder()))
                .findFirst().orElse(tags.get(0));
    }

    // ==================== 响应映射（纯） ====================

    /** 提取项目列表中的名称。 */
    public static List<String> parseProjectNames(String json) {
        try {
            HarborProject[] arr = JSON.readValue(json, HarborProject[].class);
            return Arrays.stream(arr).map(p -> p.name).filter(Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("解析 Harbor projects 响应失败，按空处理，异常类型={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /**
     * 解析 {@code repositories[].name} 并**剥掉 {@code project/} 前缀**。
     *
     * <p>Harbor 回的是全名（{@code myproj/team/app}），而第二层只该显示 {@code team/app}。
     * 剥离放在这里而不是调用方，是为了只有一处做这件事 —— 两处各剥一次就容易对不上。
     */
    public static List<String> parseRepositoryNames(String json, String project) {
        try {
            HarborRepo[] arr = JSON.readValue(json, HarborRepo[].class);
            String prefix = project + "/";
            return Arrays.stream(arr)
                    .map(r -> r.name)
                    .filter(Objects::nonNull)
                    .map(n -> n.startsWith(prefix) ? n.substring(prefix.length()) : n)
                    .toList();
        } catch (Exception e) {
            log.warn("解析 Harbor repositories 响应失败，按空处理，异常类型={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 解析 Harbor 仓库搜索结果。 */
    public static List<String> parseSearchHits(String json) {
        try {
            HarborSearch s = JSON.readValue(json, HarborSearch.class);
            if (s.repository == null) {
                return List.of();
            }
            return s.repository.stream().map(r -> r.repository_name).filter(Objects::nonNull).toList();
        } catch (Exception e) {
            log.warn("解析 Harbor search 响应失败，按空处理，异常类型={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** 提取制品及标签信息。 */
    public static List<TagInfo> parseArtifacts(String json) {
        try {
            HarborArtifact[] arr = JSON.readValue(json, HarborArtifact[].class);
            List<TagInfo> out = new ArrayList<>();
            for (HarborArtifact a : arr) {
                String tag = (a.tags != null && a.tags.length > 0) ? a.tags[0].name : a.name;
                if (tag != null) {
                    // 真实 Harbor 的字段是 `digest`；`name` 在带 tag 的 artifact 上通常也是同一个值。
                    // 两者都没有时给 null（UI 显示「—」）—— 不造一个假 digest。
                    out.add(new TagInfo(tag, a.push_time, a.size,
                            a.digest != null ? a.digest : a.name));
                }
            }
            return out;
        } catch (Exception e) {
            log.warn("解析 Harbor artifacts 响应失败，按空处理，异常类型={}", e.getClass().getSimpleName());
            return List.of();
        }
    }

    /** Harbor {@code /api/v2.0/projects} 的一行（只取用得到的字段） */
    @Data static class HarborProject { private String name; }

    /** Harbor {@code .../repositories} 的一行；{@code name} 是 {@code project/repo} 全名 */
    @Data static class HarborRepo { private String name; }

    /** 仓库检索响应的外层结构。 */
    @Data static class HarborSearch {
        private List<SearchRepo> repository;
        /** 检索结果中的仓库名称。 */
        @Data static class SearchRepo { private String repository_name; }
    }

    /**
     * Harbor {@code .../artifacts} 的一行。
     *
     * <p>⚠️ {@code name} 是 **digest**（{@code sha256:…}），人类可读的 tag 在 {@code tags[0].name} ——
     * 见 {@link #tagNameOf}。
     */
    @Data static class HarborArtifact {
        private String name;
        /** artifact 的摘要（Harbor 的真实字段名）；`name` 在带 tag 时通常同值 */
        private String digest;
        private Tag[] tags;
        private String push_time;
        private long size;
        /** 制品关联的标签名。 */
        @Data static class Tag { private String name; }
    }

    // ==================== 输入切分（纯） ====================

    /**
     * 去掉 host 之后按 {@code /} 切的段。{@code harbor.example.com/proj/app} → {@code [proj, app]}。
     *
     * <p>⚠️ <b>两边都要归一化</b>：endpoint 是自由文本、无格式校验，而 GIT 档的 placeholder 正是
     * {@code https://gitlab.example.com} —— 切类型时极易把 {@code https://}、尾斜杠、大写带进来。
     * 不归一化的话，连接照样匹配得上（{@link RegistryTargetResolver} 那边归一化了），
     * 但这里取不到段 → <b>补全静默返回空</b>，用户看不出任何线索。
     */
    public static List<String> segmentsOf(String imagePrefix, String endpoint) {
        String s = imagePrefix == null ? "" : imagePrefix.trim();
        String host = RegistryTargetResolver.normalizeEndpoint(endpoint);
        if (host.isEmpty() || !s.toLowerCase(Locale.ROOT).startsWith(host)) {
            return List.of();
        }
        String rest = s.substring(host.length());
        while (rest.startsWith("/") || rest.startsWith(":")) {
            rest = rest.substring(1);
        }
        if (rest.isEmpty()) {
            return List.of();
        }
        return Arrays.stream(rest.split("/")).filter(x -> !x.isEmpty()).toList();
    }

    /** 有 {@code :} 时返回 tag 前缀，否则 {@code null}。 */
    public static String tagPrefixOf(String imagePrefix) {
        String s = imagePrefix == null ? "" : imagePrefix.trim();
        int slash = s.lastIndexOf('/');
        int colon = s.indexOf(':', slash + 1);
        return colon >= 0 ? s.substring(colon + 1) : null;
    }

    /** 补仓库时的搜索词 = host 之后唯一那一段；打了斜杠（已进仓库）或只打了 host 时为 {@code null}。 */
    public static String searchTermOf(String imagePrefix, String endpoint) {
        List<String> segs = segmentsOf(imagePrefix, endpoint);
        return segs.size() == 1 ? segs.get(0) : null;
    }

    /**
     * 全局搜索的关键词：去掉 tag、取**最后一段**。
     * {@code ng} → {@code ng}；{@code myteam/app} → {@code app}；{@code myteam/app:1} → {@code app}。
     *
     * <p>不取第一段：那一段在「有 host」时是 host、在「无 host」时是 Docker Hub 的命名空间，
     * 语义不稳定；最后一段永远是仓库名。
     */
    public static String globalSearchTermOf(String imagePrefix) {
        String p = imagePrefix == null ? "" : imagePrefix.trim();
        if (p.isEmpty()) {
            return "";
        }
        int colon = p.lastIndexOf(':');
        if (colon >= 0 && p.indexOf('/', colon) < 0) {
            p = p.substring(0, colon);
        }
        int slash = p.lastIndexOf('/');
        return slash < 0 ? p : p.substring(slash + 1);
    }

    // ==================== URL 构造（纯） ====================

    /** 构造项目列表查询地址。 */
    public static String projectsUrl(CredentialRef c) {
        return base(c) + "/api/v2.0/projects?page_size=" + PAGE_SIZE;
    }

    /** 构造仓库列表请求地址。 */
    public static String repositoriesUrl(CredentialRef c, String project) {
        return base(c) + "/api/v2.0/projects/" + enc(project) + "/repositories?page_size=" + PAGE_SIZE;
    }

    /** 构造仓库搜索地址。 */
    public static String searchUrl(CredentialRef c, String keyword) {
        return base(c) + "/api/v2.0/search?q=" + enc(keyword);
    }

    /** 构造制品列表请求地址。 */
    public static String artifactsUrl(CredentialRef c, String project, String repository) {
        return base(c) + "/api/v2.0/projects/" + enc(project)
                + "/repositories/" + enc(repository) + "/artifacts?page_size=" + PAGE_SIZE;
    }

    private static String base(CredentialRef c) {
        String e = c.endpoint().trim();
        while (e.endsWith("/")) {
            e = e.substring(0, e.length() - 1);
        }
        return e.startsWith("http://") || e.startsWith("https://") ? e : "https://" + e;
    }

    private static String enc(String s) {
        return UriUtils.encodePathSegment(s, StandardCharsets.UTF_8);
    }

    // ==================== 候选串：**完整字符串**（纯） ====================

    /** 整理镜像仓库候选路径。 */
    public static List<String> repositoryCandidates(CredentialRef c, String project, List<String> repos) {
        List<String> out = new ArrayList<>();
        for (String r : repos) {
            String path = r.startsWith(project + "/") ? r.substring(project.length() + 1) : r;
            out.add(host(c) + "/" + project + "/" + path);
        }
        return out;
    }

    /** 生成供补全使用的标签候选项。 */
    public static List<String> tagCandidates(CredentialRef c, String project, String repo, List<String> tags) {
        return tags.stream().map(t -> host(c) + "/" + project + "/" + repo + ":" + t).toList();
    }

    /** 候选串里的 host —— 与匹配层**同一个口径**（去 scheme、去尾斜杠、小写）。 */
    private static String host(CredentialRef c) {
        return RegistryTargetResolver.normalizeEndpoint(c.endpoint());
    }

    // ==================== 浏览映射（纯） ====================

    /** 将项目查询结果转换为候选项。 */
    public static BrowseResult mapProjects(CredentialRef c, List<String> names) {
        return mapProjects(c, names, null);
    }

    /**
     * 按项目名称生成 Harbor 仓库浏览列表。
     *
     * @param c 调用方传入的仓库连接，当前映射只使用项目名称和标记
     * @param names 当前连接可浏览的项目名称列表
     * @param badge 附加到每个项目的归属标记，传 {@code null} 时不显示标记
     */
    public static BrowseResult mapProjects(CredentialRef c, List<String> names, String badge) {
        List<BrowseResult.Node> nodes = names.stream()
                .map(n -> new BrowseResult.Node(n, true, null, List.of(), badge))
                .toList();
        return new BrowseResult(List.of(), nodes);
    }

    /** 将仓库查询结果转换为候选项。 */
    public static BrowseResult mapRepositories(CredentialRef c, List<String> path, List<String> repos) {
        String project = path.get(0);
        List<BrowseResult.Node> nodes = repos.stream()
                .map(r -> new BrowseResult.Node(r, true, null, List.of()))
                .toList();
        return new BrowseResult(List.of(new BrowseResult.Crumb(project, List.of(project))), nodes);
    }

    /** 将制品查询结果转换为候选项。 */
    public static BrowseResult mapArtifacts(CredentialRef c, List<String> path, List<TagInfo> tags) {
        String project = path.get(0);
        String repo = path.get(1);
        List<BrowseResult.Node> nodes = tags.stream().map(t -> new BrowseResult.Node(
                t.name(),
                false,
                host(c) + "/" + project + "/" + repo + ":" + t.name(),
                List.of(new BrowseResult.Detail("推送时间", t.pushedAt() == null ? "—" : t.pushedAt()),
                        new BrowseResult.Detail("大小", BrowseFormat.formatSize(t.size())),
                        new BrowseResult.Detail("digest", t.digest() == null ? "—" : t.digest())))).toList();
        return new BrowseResult(List.of(
                new BrowseResult.Crumb(project, List.of(project)),
                new BrowseResult.Crumb(repo, List.of(project, repo))), nodes);
    }

    /** Harbor artifact 的人类可读 tag 在 {@code tags[0].name}；空数组时退回 artifact.name（那是 digest）。 */
    public static String tagNameOf(String[] tags, String fallback) {
        return tags != null && tags.length > 0 ? tags[0] : fallback;
    }


}
