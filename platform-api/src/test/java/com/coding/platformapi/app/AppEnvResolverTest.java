package com.coding.platformapi.app;

import com.coding.common.models.app.AppInjectDTO;
import com.coding.common.models.app.AppProblemDTO;
import com.coding.common.models.middleware.MiddlewareConnectionDTO.ConnInfo;
import com.coding.platformapi.app.AppEnvResolver.AppEnvRow;
import com.coding.platformapi.app.AppEnvResolver.Result;
import com.coding.platformapi.app.AppEnvResolver.ServiceAddr;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证依赖地址、用户和口令引用的解析。 */
class AppEnvResolverTest {

    private static final ConnInfo MYSQL = ConnInfo
            .of("mysql", "db.demo.svc.cluster.local", 3306).secret("db-sec", "user", "pass").build();
    private static final ConnInfo REDIS = ConnInfo
            .of("redis", "r.demo.svc", 6379).secret("r-sec", null, "pw").build();
    private static final Map<String, ConnInfo> DEPS = Map.of("db", MYSQL, "cache", REDIS);

    private static AppEnvRow lit(String name, String value) {
        return new AppEnvRow(name, "LITERAL", value, null, null);
    }

    private static Result run(List<AppEnvRow> rows, Map<String, ConnInfo> deps, Map<String, ServiceAddr> svcs) {
        return AppEnvResolver.resolve(rows, deps, svcs);
    }

    @Test
    void builtInUserIsNotReadFromThePasswordKey() {
        ConnInfo info = ConnInfo.of("mysql", "db", 3306).secret("db-sec", null, "root")
                .extra(Map.of("username", "root")).build();
        Result result = run(List.of(lit("USER", "${db.username}"), lit("PASSWORD", "${db.password}")), Map.of("db", info), Map.of());
        assertThat(result.problems()).isEmpty();
        assertThat(result.env().getFirst().getValue()).isEqualTo("root");
        assertThat(result.env().getFirst().getSecretName()).isNull();
        assertThat(result.env().getLast().getSecretKey()).isEqualTo("root");
        assertThat(result.env().getLast().getValue()).isNull();
    }

    @Test
    void singleHostRef() {
        Result r = run(List.of(lit("DB_HOST", "${db.host}")), DEPS, Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).containsExactly(AppInjectDTO.value("DB_HOST", "db.demo.svc.cluster.local"));
    }

    @Test
    void passwordRef() {
        Result r = run(List.of(lit("DB_PW", "${db.password}")), DEPS, Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).containsExactly(AppInjectDTO.secret("DB_PW", "db-sec", "pass"));
    }

    @Test
    void templateWithSecret() {
        Result r = run(List.of(lit("DSN", "mysql://${db.username}:${db.password}@${db.host}/x")), DEPS, Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).containsExactly(
                AppInjectDTO.secret("_REF_0", "db-sec", "user"),
                AppInjectDTO.secret("_REF_1", "db-sec", "pass"),
                inline("DSN", "mysql://$(_REF_0):$(_REF_1)@db.demo.svc.cluster.local/x"));
        assertThat(r.env()).noneMatch(d -> d.getValue() != null && d.getValue().contains("pass") && !d.getValue().contains("$("));
    }

    @Test
    void templateWithoutSecretIsPlainValue() {
        Result r = run(List.of(lit("URL", "jdbc:mysql://${db.address}/x")), DEPS, Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).containsExactly(AppInjectDTO.value("URL", "jdbc:mysql://db.demo.svc.cluster.local:3306/x"));
    }

    @Test
    void unknownDep() {
        Result r = run(List.of(lit("X", "${nope.host}")), DEPS, Map.of());
        assertThat(r.problems()).hasSize(1);
        assertThat(r.problems().getFirst().getSeverity()).isEqualTo("ERROR");
        assertThat(r.problems().getFirst().getMessage()).contains("nope");
        assertThat(r.env()).isEmpty();
    }

    @Test
    void unknownField() {
        Result r = run(List.of(lit("X", "${db.bogus}")), DEPS, Map.of());
        assertThat(r.problems()).hasSize(1);
        assertThat(r.problems().getFirst().getMessage()).contains("db").contains("bogus");
    }

    @Test
    void fieldWithoutValue() {
        Result r = run(List.of(lit("X", "${cache.username}")), DEPS, Map.of());
        assertThat(r.problems()).hasSize(1);
        assertThat(r.problems().getFirst().getMessage()).contains("cache").contains("username");
    }

    @Test
    void duplicateName() {
        Result r = run(List.of(lit("A", "1"), lit("A", "2")), DEPS, Map.of());
        assertThat(r.problems()).hasSize(1);
        assertThat(r.problems().getFirst().getMessage()).contains("A");
    }

    @Test
    void reservedPrefix() {
        Result r = run(List.of(lit("_REF_x", "1")), DEPS, Map.of());
        assertThat(r.problems()).hasSize(1);
        assertThat(r.problems().getFirst().getSeverity()).isEqualTo("ERROR");
    }

    @Test
    void esUrlFollowsSchemeFromConnectionInfo() {
        ConnInfo on = ConnInfo.of("elasticsearch", "es.demo.svc", 9200).extra(Map.of("scheme", "https")).build();
        ConnInfo off = ConnInfo.of("elasticsearch", "es.demo.svc", 9200).extra(Map.of("scheme", "http")).build();
        ConnInfo other = ConnInfo.of("redis", "r.demo.svc", 6379).extra(Map.of("scheme", "https")).build();
        Result r = run(List.of(lit("A", "${on.url}"), lit("B", "${off.url}"), lit("C", "${other.url}")),
                Map.of("on", on, "off", off, "other", other), Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).extracting(AppInjectDTO::getValue)
                .containsExactly("https://es.demo.svc:9200", "http://es.demo.svc:9200", "http://r.demo.svc:6379");
        AppEnvResolver.TextResult t = AppEnvResolver.resolveText("/etc/a.yaml", "es: ${on.url}\n",
                Map.of("on", on), Map.of());
        assertThat(t.value()).isEqualTo("es: https://es.demo.svc:9200\n");
    }

    @Test
    void esTlsUrl() {
        ConnInfo es = ConnInfo.of("elasticsearch", "https://es.demo.svc", 9200).build();
        ConnInfo plain = ConnInfo.of("elasticsearch", "es.demo.svc", 9200).build();
        Result r = run(List.of(lit("A", "${es.url}"), lit("B", "${plain.url}")),
                Map.of("es", es, "plain", plain), Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).extracting(AppInjectDTO::getValue)
                .containsExactly("https://es.demo.svc", "http://es.demo.svc:9200");
    }

    @Test
    void serviceRef() {
        Result r = run(List.of(lit("API", "${api.url}"), lit("P", "${api.port}"), lit("H", "${api.host}")),
                DEPS, Map.of("api", new ServiceAddr("app-api", 8080)));
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).extracting(AppInjectDTO::getValue)
                .containsExactly("http://app-api:8080", "8080", "app-api");
    }

    @Test
    void secretRowAndPlainLiteral() {
        Result r = run(List.of(new AppEnvRow("S", "SECRET", null, "my-sec", "k"), lit("L", "info")), DEPS, Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.env()).containsExactly(AppInjectDTO.secret("S", "my-sec", "k"), AppInjectDTO.value("L", "info"));
    }

    @Test
    void referencesCollectsKeys() {
        assertThat(AppEnvResolver.references(List.of(lit("A", "${db.host}:${cache.port}"), lit("B", "x"),
                new AppEnvRow("S", "SECRET", null, "s", "k")))).containsExactlyInAnyOrder("db", "cache");
    }

    /** 整段引用不分配编号。同名同键跨依赖复用，不同名或不同键必须各自绑定。 */
    @Test
    void reusesOnlyTheSameSecretAndKeyInFirstUseOrder() {
        ConnInfo another = ConnInfo.of("mysql", "other", 3306).secret("other-sec", "user", "pass").build();
        Map<String, ConnInfo> connections = Map.of("db", MYSQL, "alias", MYSQL, "another", another);
        List<AppEnvRow> rows = List.of(lit("DIRECT", "${db.password}"),
                lit("URL", "${db.username}:${db.password}@${db.host}:${db.port}"),
                lit("REUSE", "${alias.password}${db.password}${another.password}"),
                lit("TAIL", "suffix=${db.username}"));

        Result result = run(rows, connections, null);

        assertThat(result.problems()).isEmpty();
        assertThat(result.env()).containsExactly(
                AppInjectDTO.secret("DIRECT", "db-sec", "pass"),
                AppInjectDTO.secret("_REF_0", "db-sec", "user"),
                AppInjectDTO.secret("_REF_1", "db-sec", "pass"),
                inline("URL", "$(_REF_0):$(_REF_1)@db.demo.svc.cluster.local:3306"),
                AppInjectDTO.secret("_REF_2", "other-sec", "pass"),
                inline("REUSE", "$(_REF_1)$(_REF_1)$(_REF_2)"),
                inline("TAIL", "suffix=$(_REF_0)"));
        // 同一解析器处理下一个服务时，编号和缓存均从头开始。
        assertThat(run(List.of(lit("SECOND", "x${db.password}")), connections, null).env())
                .containsExactly(AppInjectDTO.secret("_REF_0", "db-sec", "pass"), inline("SECOND", "x$(_REF_0)"));
    }

    /** 一行所有引用都检查完才决定是否生成注入项，错误行仍占用原变量名。 */
    @Test
    void failedLineReportsEveryErrorWithoutReservingHiddenNames() {
        Result result = run(List.of(lit("BAD", "${db.password}${missing.host}${cache.username}"),
                lit("BAD", "again"), lit("GOOD", "user=${db.username}")), DEPS, null);

        assertThat(result.problems()).extracting(AppProblemDTO::getMessage).containsExactly(
                "环境变量 BAD：引用了不存在的依赖或服务 missing",
                "环境变量 BAD：依赖 cache 没有字段 username（或该字段无值）",
                "环境变量 BAD 重复定义");
        assertThat(result.env()).containsExactly(AppInjectDTO.secret("_REF_0", "db-sec", "user"),
                inline("GOOD", "user=$(_REF_0)"));
    }

    /** 兼容未显式声明类型的旧变量，空值与没有依赖的场景保持原义。 */
    @Test
    void preservesUnspecifiedKindsEmptyValuesAndDependencyPrecedence() {
        assertThat(run(null, null, null).env()).isEmpty();
        Result result = run(List.of(lit("EMPTY", null), new AppEnvRow("A", null, "plain", null, null),
                new AppEnvRow("B", "", "${db.host}", null, null), lit("C", "${api.url}")),
                DEPS, Map.of("db", new ServiceAddr("another", 9999), "api", new ServiceAddr("api", 80)));
        assertThat(result.problems()).isEmpty();
        assertThat(result.env()).containsExactly(AppInjectDTO.value("EMPTY", ""), AppInjectDTO.value("A", "plain"),
                AppInjectDTO.value("B", "db.demo.svc.cluster.local"), AppInjectDTO.value("C", "http://api:80"));
    }

    /** 字面美元符紧贴凭据时不能吃掉平台引用，用户已写的原生引用与转义引用保留原义。 */
    @Test
    void escapesDollarAtSecretBoundaryAndKeepsNativeReferences() {
        String literal = "cost=$${db.password} / $(HOST) / $$(HOME) / $5 / ${db.host} / $${db.password}";
        Result result = run(List.of(lit("DSN", literal), lit("LABEL", "$$ / $(HOST) / $${db.host}")), DEPS, null);

        assertThat(result.problems()).isEmpty();
        assertThat(result.env()).containsExactly(AppInjectDTO.secret("_REF_0", "db-sec", "pass"),
                inline("DSN", "cost=$$$(_REF_0) / $(HOST) / $$(HOME) / $5 / db.demo.svc.cluster.local / $$$(_REF_0)"),
                AppInjectDTO.value("LABEL", "$$ / $(HOST) / $db.demo.svc.cluster.local"));
    }

    /** 已成对的美元符号保持原样，未闭合的原生引用前缀也不能占用隐藏变量的右括号。 */
    @Test
    void protectsGeneratedReferencesAfterEscapedAndIncompleteNativeText() {
        Result result = run(List.of(lit("EVEN", "$$${db.password}"),
                lit("ODD", "$$$${db.password}"),
                lit("OPEN", "$(prefix ${db.password})"),
                lit("PLAIN", "$(prefix ${db.host})")), DEPS, null);
        assertThat(result.env()).containsExactly(AppInjectDTO.secret("_REF_0", "db-sec", "pass"),
                inline("EVEN", "$$$(_REF_0)"), inline("ODD", "$$$$$(_REF_0)"),
                inline("OPEN", "$$(prefix $(_REF_0))"), AppInjectDTO.value("PLAIN", "$(prefix db.demo.svc.cluster.local)"));
    }

    /** 原生引用读到第一个右括号就结束，不能把已经结束的前缀改写成另一次变量展开。 */
    @Test
    void closedNativeTextBeforeASecretStaysVerbatim() {
        String prefix = "$(unresolved $(HOST)) / $(other(name) / $$(HOST) / ";
        Result result = run(List.of(lit("DSN", prefix + "${db.password}"),
                lit("NEXT", prefix + "$(open ${db.username}")), DEPS, null);

        assertThat(result.problems()).isEmpty();
        assertThat(result.env()).containsExactly(AppInjectDTO.secret("_REF_0", "db-sec", "pass"),
                inline("DSN", prefix + "$(_REF_0)"), AppInjectDTO.secret("_REF_1", "db-sec", "user"),
                inline("NEXT", prefix + "$$(open $(_REF_1)"));
    }

    /** 直接绑定和拼接使用相同的凭据完整性检查。空名称或空键不能退化为普通空变量。 */
    @Test
    void incompleteCredentialsProduceNoInjection() {
        ConnInfo blankName = ConnInfo.of("mysql", "one", 3306).secret(" ", "user", "pass").build();
        ConnInfo blankKey = ConnInfo.of("mysql", "two", 3306).secret("s", "", " ").build();
        Result result = run(List.of(new AppEnvRow("A", "SECRET", null, null, "key"),
                new AppEnvRow("B", "SECRET", null, "name", " "),
                lit("C", "${one.password}"), lit("D", "jdbc:${two.username}:${two.password}"),
                lit("OK", "${one.host}")), Map.of("one", blankName, "two", blankKey), null);

        assertThat(result.env()).containsExactly(AppInjectDTO.value("OK", "one"));
        assertThat(result.problems()).hasSize(5).allMatch(p -> "ERROR".equals(p.getSeverity()));
        assertThat(result.problems()).extracting(AppProblemDTO::getMessage).anyMatch(m -> m.contains("A") && m.contains("Secret"))
                .anyMatch(m -> m.contains("B") && m.contains("Secret"));
    }

    /** 快照可以绕过保存时的校验，非法行不应伪装为普通配置，也不能吞掉后续正常行。 */
    @Test
    void malformedRowsAreRejectedAlongsideValidRows() {
        Result result = run(List.of(lit(" ", "v"), lit("1NAME", "v"), lit("_REF_x", "v"),
                new AppEnvRow("BAD_KIND", "OTHER", "v", null, null),
                lit("BROKEN", "${db}"), lit("PARTIAL", "${db.host}${missing"),
                new AppEnvRow("MISSING", "REF", null, null, null), lit("GOOD", "ok")), DEPS, null);

        assertThat(result.env()).containsExactly(AppInjectDTO.value("GOOD", "ok"));
        assertThat(result.problems()).hasSize(7).allMatch(p -> "ERROR".equals(p.getSeverity()));
        assertThat(result.problems()).extracting(AppProblemDTO::getMessage).anyMatch(m -> m.contains("BROKEN"))
                .anyMatch(m -> m.contains("PARTIAL")).anyMatch(m -> m.contains("BAD_KIND"));
    }

    /** 内置用户名可以作为普通环境变量使用，配置文件只允许地址类字段。 */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "elasticsearch"})
    void builtInUsernameStaysAvailableOnlyToEnvironment(String protocol) {
        String user = "mysql".equals(protocol) ? "root" : "elastic";
        ConnInfo info = ConnInfo.of(protocol, "db", 3306).extra(Map.of("username", user)).build();
        Map<String, ConnInfo> connections = Map.of("db", info);
        Result env = run(List.of(lit("USER", "${db.username}")), connections, null);
        assertThat(env.env()).containsExactly(AppInjectDTO.value("USER", user));
        AppEnvResolver.TextResult file = AppEnvResolver.resolveText("/etc/app.yaml",
                "host=${db.host} user=${db.username}", connections, null);
        assertThat(file.value()).isNull();
        assertThat(file.problems()).singleElement().satisfies(p -> assertThat(p.getMessage())
                .contains("/etc/app.yaml", "${db.username}").doesNotContain(user));
    }

    /** 配置文件中的残缺引用不能在回滚时作为字面量落入 ConfigMap。 */
    @Test
    void malformedFileReferencesNeverProducePartialText() {
        AppEnvResolver.TextResult file = AppEnvResolver.resolveText("/app.conf",
                "host=${db.host} and ${oops", DEPS, null);
        assertThat(file.value()).isNull();
        assertThat(file.problems()).singleElement().satisfies(p -> assertThat(p.getMessage())
                .contains("/app.conf", "引用格式"));
    }

    private static AppInjectDTO inline(String name, String value) {
        AppInjectDTO item = AppInjectDTO.value(name, value);
        item.setInline(true);
        return item;
    }

    // ---------------------------------------------------------------- 配置文件内容

    @Test
    void textResolvesAddressFieldsInPlace() {
        AppEnvResolver.TextResult r = AppEnvResolver.resolveText("/etc/app.yaml",
                "db: ${db.address}\nurl: ${api.url}\nport: ${cache.port}\n",
                DEPS, Map.of("api", new ServiceAddr("shop-api", 8080)));
        assertThat(r.problems()).isEmpty();
        assertThat(r.value()).isEqualTo(
                "db: db.demo.svc.cluster.local:3306\nurl: http://shop-api:8080\nport: 6379\n");
    }

    @Test
    void textRefusesCredentialFieldsAndUnknownTargets() {
        AppEnvResolver.TextResult secret = AppEnvResolver.resolveText("/etc/app.yaml",
                "pw: ${db.password}", DEPS, Map.of());
        assertThat(secret.value()).isNull();
        assertThat(secret.problems()).singleElement()
                .satisfies(p -> assertThat(p.getMessage()).contains("/etc/app.yaml").contains("${db.password}"));

        AppEnvResolver.TextResult missing = AppEnvResolver.resolveText("/etc/app.yaml",
                "x: ${nope.host}", DEPS, Map.of());
        assertThat(missing.problems()).singleElement()
                .satisfies(p -> assertThat(p.getMessage()).contains("nope"));
    }

    @Test
    void textWithoutReferencesIsReturnedVerbatim() {
        AppEnvResolver.TextResult r = AppEnvResolver.resolveText("/etc/a", "plain $(NOT_A_REF) text", DEPS, Map.of());
        assertThat(r.problems()).isEmpty();
        assertThat(r.value()).isEqualTo("plain $(NOT_A_REF) text");
    }
}
