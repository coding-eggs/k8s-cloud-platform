package com.coding.platformapi.app;

import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 环境变量行的引用解析。纯函数（无 Spring、不碰集群/库）。
 *
 * <p>引用写法 {@code ${依赖.字段}}：中间件/外部连接可引用 host/port/address/username/password/url，
 * 有端口的服务可引用 host/port/url。密码只保留 Secret 引用，连接提供的内置用户名可直接使用。
 * 拼接串里含凭据时，先生成隐藏变量 {@code _REF_n}（排在使用它的变量之前），
 * 再以 {@code $(_REF_n)} 展开，结果标 {@code inline=true}。
 */
public final class AppEnvResolver {

    /**
     * kind：LITERAL / REF / SECRET。含 "${" 的 LITERAL 视作 REF。
     *
     * @param name 环境变量名
     * @param kind 变量来源类型
     * @param value 变量值
     * @param secretName Secret 名称
     * @param secretKey Secret 中的数据键
     */
    public record AppEnvRow(String name, String kind, String value, String secretName, String secretKey) {
    }

    /**
     * 依赖服务的主机和端口。
     *
     * @param host 服务主机地址
     * @param port 服务端口
     */
    public record ServiceAddr(String host, int port) {
    }

    /**
     * 环境变量解析结果及发现的配置问题。
     *
     * @param env 解析后的环境变量
     * @param problems 解析过程中发现的问题
     */
    public record Result(List<AppInjectDTO> env, List<AppProblemDTO> problems) {
    }

    /**
     * 文本替换结果：有问题时 value 为 null。
     *
     * @param value 解析后的文本
     * @param problems 解析过程中发现的问题
     */
    public record TextResult(String value, List<AppProblemDTO> problems) {
    }

    /** 保存和发布共用配置文件字段白名单，内置用户名即使是普通值也不允许写进文件。 */
    static final List<String> FILE_REF_FIELDS = List.of("host", "port", "address", "url");
    static final String HIDDEN_PREFIX = "_REF_";

    // 保留旧版集群支持的变量名范围，允许 spring.datasource.url 等带点的名字。
    private static final Pattern ENV_NAME = Pattern.compile("^[-._A-Za-z][-._A-Za-z0-9]*$");
    private static final Pattern REF = Pattern.compile("\\$\\{(?<target>[^.${}]+)\\.(?<field>[^${}]+)}");

    // 先跳过已成对的美元符号，只匹配紧邻左括号或片段末尾的单个美元符号。
    private static final Pattern INLINE_TOKEN = Pattern.compile("\\$\\$|\\$(?=\\(|\\z)");

    private AppEnvResolver() {
    }

    /**
     * 把配置文件里的引用替换为地址类字段，任何一处失败都不返回部分内容。
     *
     * @param label 配置文件路径，用于定位问题
     * @param text 文件原文，空值按空字符串处理
     * @param deps 当前应用可用的依赖连接
     * @param services 当前应用有端口的服务
     * @return 可写入 ConfigMap 的完整文本或问题列表
     */
    public static TextResult resolveText(String label, String text, Map<String, ConnInfo> deps,
                                         Map<String, ServiceAddr> services) {
        String value = text == null ? "" : text;
        List<AppProblemDTO> problems = new ArrayList<>();
        if (malformedReference(value)) {
            return new TextResult(null, List.of(AppProblemDTO.error(null, fileSyntaxError(label))));
        }
        Map<String, ConnInfo> connections = deps == null ? Map.of() : deps;
        Map<String, ServiceAddr> addresses = services == null ? Map.of() : services;
        Matcher matcher = REF.matcher(value);
        StringBuilder content = new StringBuilder();
        int last = 0;
        while (matcher.find()) {
            content.append(value, last, matcher.start());
            last = matcher.end();
            // 回滚会直接读取历史快照。先按字段名拦截用户名、密码，再查找允许写入文件的地址。
            if (!FILE_REF_FIELDS.contains(matcher.group("field"))) {
                problems.add(AppProblemDTO.error(null, forbiddenFileField(label, matcher.group())));
                continue;
            }
            // 依赖优先于同名服务，查找失败仍继续收集本文件的其他问题。
            Resolved field = lookup("配置文件 " + label, matcher.group("target"), matcher.group("field"),
                    connections, addresses, problems);
            if (field == null) {
                continue;
            }
            if (field.isSecret()) {
                problems.add(AppProblemDTO.error(null, forbiddenFileField(label, matcher.group())));
                continue;
            }
            content.append(field.value());
        }
        content.append(value, last, value.length());
        return new TextResult(problems.isEmpty() ? content.toString() : null, problems);
    }

    /** 保存时仅检查引用语法和字段范围，无需依赖已经上线。沿用首个问题阻止保存的顺序。 */
    static String fileContentProblem(String path, String content) {
        if (malformedReference(content)) {
            return fileSyntaxError(path);
        }
        Matcher matcher = REF.matcher(content);
        while (matcher.find()) {
            if (!FILE_REF_FIELDS.contains(matcher.group("field"))) {
                return forbiddenFileField(path, matcher.group());
            }
        }
        return null;
    }

    private static String fileSyntaxError(String path) {
        return "配置文件 " + path + " 的引用格式不正确，应为 ${依赖.字段}";
    }

    private static String forbiddenFileField(String path, String reference) {
        return "配置文件 " + path + " 引用了 " + reference + "：配置文件内容会明文写进 ConfigMap，只能引用 "
                + String.join("、", FILE_REF_FIELDS) + "；用户名、密码等凭据请用环境变量引用";
    }

    /** 文本里引用到的依赖/服务 key。 */
    public static Set<String> referencesIn(String text) {
        Set<String> out = new LinkedHashSet<>();
        if (text != null) {
            Matcher m = REF.matcher(text);
            while (m.find()) {
                out.add(m.group("target"));
            }
        }
        return out;
    }

    /** 文本里的全部引用 {@code [key, field]}，按出现顺序。 */
    public static List<String[]> referenceParts(String text) {
        List<String[]> out = new ArrayList<>();
        if (text != null) {
            Matcher m = REF.matcher(text);
            while (m.find()) {
                out.add(new String[]{m.group("target"), m.group("field")});
            }
        }
        return out;
    }

    /**
     * 一个已解析的字段：普通值或 Secret 位置。
     *
     * @param value 解析出的变量值
     * @param secretName Secret 名称
     * @param secretKey Secret 中的数据键
     */
    private record Resolved(String value, String secretName, String secretKey) {
        boolean isSecret() {
            return secretName != null;
        }
    }

    /**
     * 本行中已确认的引用，原文区间和字段值一起传递。
     *
     * @param start 引用起始位置，包含起始符
     * @param end 引用后的第一个位置，作为原文区间的右开端点
     * @param field 依赖或服务字段的解析结果
     */
    private record ReferenceMatch(int start, int end, Resolved field) {
        boolean covers(String text) {
            return start == 0 && end == text.length();
        }
    }

    /**
     * 同一节点中隐藏变量的复用条件。
     *
     * @param name 应用命名空间内实际引用的 Secret 名
     * @param key 对应的数据键
     */
    private record SecretRef(String name, String key) {
    }

    /**
     * 按输入顺序解析单个工作负载的环境变量，错误行不写入注入项，其他行继续解析。
     *
     * @param rows 用户配置或历史快照中的环境变量，空值按无变量处理
     * @param deps 当前应用可用的连接，查询时优先于同名服务
     * @param services 当前应用有端口的服务
     * @return 依次生成的注入项和校验问题，存在错误时调用方应阻止发布
     */
    public static Result resolve(List<AppEnvRow> rows, Map<String, ConnInfo> deps,
                                 Map<String, ServiceAddr> services) {
        List<AppInjectDTO> env = new ArrayList<>();
        List<AppProblemDTO> problems = new ArrayList<>();
        Set<String> names = new HashSet<>();
        Map<SecretRef, String> hiddenNames = new HashMap<>();
        Map<String, ConnInfo> connections = deps == null ? Map.of() : deps;
        Map<String, ServiceAddr> addresses = services == null ? Map.of() : services;

        for (AppEnvRow row : rows == null ? List.<AppEnvRow>of() : rows) {
            // 先登记名称。即使该行引用失败，后续同名变量仍要报重复定义。
            String issue = rowProblem(row, names);
            if (issue != null) {
                problems.add(AppProblemDTO.error(null, issue));
                continue;
            }
            if ("SECRET".equals(row.kind())) {
                env.add(AppInjectDTO.secret(row.name(), row.secretName(), row.secretKey()));
                continue;
            }

            // 先收集本行的全部引用错误，失败行不得占用隐藏变量编号。
            String value = row.value() == null ? "" : row.value();
            int previousErrors = problems.size();
            List<ReferenceMatch> matches = resolveReferences(row.name(), value, connections, addresses, problems);
            if (problems.size() != previousErrors) {
                continue;
            }
            if (matches.isEmpty()) {
                env.add(AppInjectDTO.value(row.name(), value));
                continue;
            }
            // 整段引用直接绑定普通值或 Secret。仅拼接时才需要提前注入隐藏变量。
            ReferenceMatch first = matches.getFirst();
            if (first.covers(value)) {
                Resolved field = first.field();
                env.add(field.isSecret() ? AppInjectDTO.secret(row.name(), field.secretName(), field.secretKey())
                        : AppInjectDTO.value(row.name(), field.value()));
                continue;
            }
            // 同一节点的多行可以复用凭据，隐藏变量排在首次引用它的拼接项之前。
            AppInjectDTO template = buildTemplate(row.name(), value, matches, hiddenNames, env);
            env.add(template);
        }
        return new Result(env, problems);
    }

    /** 快照不一定经过当前表单校验，按原顺序检查名称、重复项和内容。 */
    private static String rowProblem(AppEnvRow row, Set<String> names) {
        if (row == null) {
            return "环境变量行格式错误";
        }
        if (row.name() == null || row.name().isBlank()) {
            return "环境变量名不能为空";
        }
        // 名称不合法或占用隐藏前缀时，不将它登记为用户变量。
        String issue = nameProblem(row.name());
        if (issue != null) {
            return issue;
        }
        if (!names.add(row.name())) {
            return "环境变量 " + row.name() + " 重复定义";
        }
        // 保存时已把无引用的文本识别为 LITERAL。历史快照明确标为 REF 却没有引用时不能发空值。
        if ("REF".equals(row.kind()) && !hasReference(row.value())) {
            return "环境变量 " + row.name() + " 的引用格式不正确，应为 ${依赖.字段}";
        }
        // 与保存时共用变量类型、Secret 完整性和模板语法校验。
        return valueProblem(row);
    }

    /** 保存、晋级补入和发布前复核共用变量名规则。 */
    static String nameProblem(String name) {
        if (!ENV_NAME.matcher(name).matches()) {
            return "环境变量名不合法：" + name;
        }
        if (name.startsWith(HIDDEN_PREFIX)) {
            return "环境变量 " + name + " 使用了保留前缀 " + HIDDEN_PREFIX;
        }
        return null;
    }

    /** 允许未声明类型的旧文本行，显式 Secret 必须有名称和键。 */
    static String valueProblem(AppEnvRow row) {
        String kind = row.kind();
        if ("SECRET".equals(kind)) {
            return blank(row.secretName()) || blank(row.secretKey())
                    ? "环境变量 " + row.name() + " 引用 Secret 时必须填 Secret 名和键" : null;
        }
        if (!blank(kind) && !"LITERAL".equals(kind) && !"REF".equals(kind)) {
            return "环境变量 " + row.name() + " 的类型不支持：" + kind;
        }
        return malformedReference(row.value()) ? "环境变量 " + row.name() + " 的引用格式不正确，应为 ${依赖.字段}" : null;
    }

    /** 去掉全部合法引用后仍有起始符，说明至少有一个引用不完整。 */
    private static boolean malformedReference(String text) {
        return text != null && text.contains("${") && stripReferences(text).contains("${");
    }

    private static boolean blank(String text) {
        return text == null || text.isBlank();
    }

    /** 匹配结果携带其原文区间，不能因中间某一项查找失败而把后续值替换到错误的位置。 */
    private static List<ReferenceMatch> resolveReferences(String name, String value, Map<String, ConnInfo> deps,
                                                           Map<String, ServiceAddr> services, List<AppProblemDTO> problems) {
        List<ReferenceMatch> matches = new ArrayList<>();
        Matcher matcher = REF.matcher(value);
        while (matcher.find()) {
            // 依赖和服务支持的字段不同，查不到时由 lookup 追加对应的错误提示。
            Resolved field = lookup("环境变量 " + name, matcher.group("target"), matcher.group("field"),
                    deps, services, problems);
            if (field != null) {
                matches.add(new ReferenceMatch(matcher.start(), matcher.end(), field));
            }
        }
        return matches;
    }

    /** 按原文顺序合并普通值。含凭据的拼接串走容器 env.value，其他值仍由 ConfigMap 提供。 */
    private static AppInjectDTO buildTemplate(String name, String value, List<ReferenceMatch> matches,
                                               Map<SecretRef, String> hiddenNames, List<AppInjectDTO> env) {
        StringBuilder output = new StringBuilder();
        StringBuilder literal = new StringBuilder();
        int last = 0;
        boolean inline = false;
        for (ReferenceMatch match : matches) {
            literal.append(value, last, match.start());
            last = match.end();
            Resolved field = match.field();
            if (!field.isSecret()) {
                literal.append(field.value());
                continue;
            }
            // 以实际 Secret 名和键复用，两个依赖别名指向同一凭据时也只生成一项。
            SecretRef secret = new SecretRef(field.secretName(), field.secretKey());
            String hidden = hiddenNames.get(secret);
            if (hidden == null) {
                hidden = HIDDEN_PREFIX + hiddenNames.size();
                hiddenNames.put(secret, hidden);
                env.add(AppInjectDTO.secret(hidden, secret.name(), secret.key()));
            }
            // 只处理隐藏引用之前的文字，不能对平台生成的 $(_REF_n) 再做转义。
            appendBeforeSecret(output, literal);
            output.append("$(").append(hidden).append(')');
            literal.setLength(0);
            inline = true;
        }
        output.append(literal).append(value, last, value.length());
        AppInjectDTO item = AppInjectDTO.value(name, output.toString());
        item.setInline(inline);
        return item;
    }

    /**
     * Kubelet 将 $$ 视为字面美元符号，$(NAME) 保留原生展开。
     * 片段末尾落单的 $ 会和下一引用配对，未闭合的 $( 会吞掉引用的右括号，只有这两处需要补转义。
     */
    private static void appendBeforeSecret(StringBuilder output, StringBuilder literal) {
        // 原生引用以遇到的第一个右括号结束。只有最后一个右括号之后的片段可能影响下一条隐藏引用。
        int lastClose = literal.lastIndexOf(")");
        Matcher tokens = INLINE_TOKEN.matcher(literal);
        while (tokens.find()) {
            if (tokens.start() > lastClose && "$".equals(tokens.group())) {
                tokens.appendReplacement(output, Matcher.quoteReplacement("$$"));
            }
        }
        tokens.appendTail(output);
    }

    /** 值里是否含合法的 {@code ${x.y}} 引用。 */
    public static boolean hasReference(String value) {
        return value != null && REF.matcher(value).find();
    }

    /** 去掉合法引用后剩下的字面文本；用来判断一个「引用」值里是否夹带了明文。 */
    public static String stripReferences(String value) {
        return value == null ? "" : REF.matcher(value).replaceAll("");
    }

    /** 被引用的依赖/服务 key（供「使用方」反查与拓扑）。SECRET 行不含引用。 */
    public static Set<String> references(List<AppEnvRow> rows) {
        Set<String> out = new LinkedHashSet<>();
        for (AppEnvRow row : rows == null ? List.<AppEnvRow>of() : rows) {
            if (row == null || "SECRET".equals(row.kind()) || row.value() == null) {
                continue;
            }
            Matcher m = REF.matcher(row.value());
            while (m.find()) {
                out.add(m.group("target"));
            }
        }
        return out;
    }

    /** 从已解析的依赖中查找环境变量引用的字段。 */
    private static Resolved lookup(String who, String dep, String field, Map<String, ConnInfo> deps,
                                   Map<String, ServiceAddr> services, List<AppProblemDTO> problems) {
        ConnInfo c = deps.get(dep);
        if (c != null) {
            Resolved r = connField(c, field);
            if (r == null) {
                problems.add(AppProblemDTO.error(null, who + "：依赖 " + dep + " 没有字段 " + field
                        + "（或该字段无值）"));
            }
            return r;
        }
        ServiceAddr a = services.get(dep);
        if (a != null) {
            Resolved r = switch (field) {
                case "host" -> new Resolved(a.host(), null, null);
                case "port" -> new Resolved(String.valueOf(a.port()), null, null);
                case "url" -> new Resolved("http://" + a.host() + ":" + a.port(), null, null);
                default -> null;
            };
            if (r == null) {
                problems.add(AppProblemDTO.error(null, who + "：服务 " + dep + " 没有字段 " + field));
            }
            return r;
        }
        problems.add(AppProblemDTO.error(null, who + "：引用了不存在的依赖或服务 " + dep));
        return null;
    }

    private static Resolved connField(ConnInfo c, String field) {
        boolean hasSecret = !blank(c.getSecretName());
        return switch (field) {
            case "host" -> c.getHost() == null ? null : new Resolved(c.getHost(), null, null);
            case "port" -> c.getPort() == null ? null : new Resolved(String.valueOf(c.getPort()), null, null);
            case "address" -> c.getHost() == null ? null : new Resolved(address(c), null, null);
            case "url" -> c.getHost() == null ? null : new Resolved(url(c), null, null);
            // MySQL 和 Elasticsearch 等产品可直接提供内置用户名，只有其余账号才查找用户名的 Secret 键。
            case "username" -> c.getExtra() != null && c.getExtra().get("username") != null
                    ? new Resolved(c.getExtra().get("username"), null, null)
                    : hasSecret && !blank(c.getUsernameKey())
                    ? new Resolved(null, c.getSecretName(), c.getUsernameKey()) : null;
            case "password" -> hasSecret && !blank(c.getPasswordKey())
                    ? new Resolved(null, c.getSecretName(), c.getPasswordKey()) : null;
            default -> null;
        };
    }

    private static boolean isUrl(String host) {
        return host.startsWith("http://") || host.startsWith("https://");
    }

    /** host 可能是完整 URL：已带协议则原样返回（端口已在里面），否则补 http:// 与端口。 */
    private static String url(ConnInfo c) {
        if (isUrl(c.getHost())) {
            return c.getHost();
        }
        // ES 的协议取自连接信息（实例 TLS 开关）；其它类型一律 http
        String scheme = "elasticsearch".equals(c.getProtocol()) && c.getExtra() != null
                && "https".equals(c.getExtra().get("scheme")) ? "https" : "http";
        return scheme + "://" + c.getHost() + (c.getPort() == null ? "" : ":" + c.getPort());
    }

    /** host:port；host 若是完整 URL 则去掉协议与路径，已带端口就不再追加。 */
    private static String address(ConnInfo c) {
        String h = c.getHost();
        if (isUrl(h)) {
            h = h.substring(h.indexOf("://") + 3);
        }
        int slash = h.indexOf('/');
        if (slash >= 0) {
            h = h.substring(0, slash);
        }
        return h.contains(":") || c.getPort() == null ? h : h + ":" + c.getPort();
    }
}
