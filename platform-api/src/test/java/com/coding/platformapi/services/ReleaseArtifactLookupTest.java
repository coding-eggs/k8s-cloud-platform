package com.coding.platformapi.services;

import com.coding.data.mapper.system.PlatformPipelineRunMapper;
import com.coding.data.models.system.PlatformApplication;
import com.coding.data.models.system.PlatformPipelineRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** 验证发布制品的批量读取与匹配条件。 */
class ReleaseArtifactLookupTest {
    private static final String A = "registry.local:5000/team/api:main";
    private static final String B = "registry.local:5000/team/web:main";
    private static final String DIGEST_A = "sha256:" + "a".repeat(64);
    private static final String DIGEST_B = "sha256:" + "b".repeat(64);
    private static final String SHA_A = "1".repeat(40);
    private static final String SHA_B = "2".repeat(40);
    private static final String CANVAS = """
            {"nodes":[{"id":"git-a","type":"git"},{"id":"git-b","type":"git"},{"id":"java","type":"java"},
                      {"id":"push-a","type":"image"},{"id":"push-b","type":"image"}],
             "edges":[{"from":"git-a","to":"java"},{"from":"java","to":"push-a"},{"from":"git-b","to":"push-b"}]}
            """;
    private static final String ARTIFACTS = """
            [{"nodeName":"push-a","image":"%s","digest":"%s"},{"nodeName":"push-b","image":"%s","digest":"%s"}]
            """.formatted(A, DIGEST_A, B, DIGEST_B);
    private static final String SOURCES = """
            [{"nodeId":"git-a","repo":"repo-a","sha":"%s","message":"fix api"},
             {"nodeId":"git-b","repo":"repo-b","sha":"%s","message":"fix web"}]
            """.formatted(SHA_A, SHA_B);
    private final PlatformApplication app = new PlatformApplication();
    private JdbcTemplate db;
    private PlatformPipelineRunMapper mapper;
    private ReleaseArtifactLookup lookup;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach
    void setup() throws Exception {
        app.setTenantId("t");
        app.setClusterId("c");
        app.setNamespace("dev");
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("""
                create table platform_pipeline_run (id varchar primary key, run_name varchar, pipeline_id varchar,
                    tenant_id varchar, cluster_id varchar, namespace varchar, status varchar, artifacts_json text,
                    source_json text, canvas_json text, created_at int, namespace_retired boolean default false)
                """);
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformPipelineRunMapper.xml"));
        SqlSessionTemplate session = new SqlSessionTemplate(factory.getObject());
        mapper = mock(PlatformPipelineRunMapper.class, delegatesTo(session.getMapper(PlatformPipelineRunMapper.class)));
        lookup = new ReleaseArtifactLookup(mapper);
    }

    private void run(String name, int created, String sources) {
        db.update("""
                insert into platform_pipeline_run values (?, ?, 'pipeline', 't', 'c', 'dev', 'SUCCEEDED', ?, ?, ?, ?, false)
                """, name, name, ARTIFACTS, sources, CANVAS, created);
    }

    @Test
    void batchesAllServicesAndChecksFullImageAndDigestOnTheSameArtifact() {
        run("build", 1, SOURCES);
        Map<String, ReleaseArtifactLookup.Match> matches = lookup.find(app, Map.of(
                "api", A + "@" + DIGEST_A, "worker", A + "@" + DIGEST_A, "web", B + "@" + DIGEST_B,
                "different-tag", A.replace(":main", ":other") + "@" + DIGEST_A,
                "different-repo", A.replace("team/", "other/") + "@" + DIGEST_A,
                "different-object", A + "@" + DIGEST_B, "mutable", B));
        assertThat(matches).containsOnlyKeys("api", "worker", "web");
        assertThat(matches.get("api").nodeName()).isEqualTo("push-a");
        assertThat(matches.get("worker")).isEqualTo(matches.get("api"));
        assertThat(matches.get("web").nodeName()).isEqualTo("push-b");
        assertThat(matches.get("api").run().getSourceJson()).isEqualTo(SOURCES);
        assertThat(matches.get("api").run().getCanvasJson()).isEqualTo(CANVAS);
        verify(mapper).listArtifactSources(eq("t"), eq("c"), eq("dev"), anyList());
    }

    @Test
    void mutableTagsAndMalformedReferencesNeverTriggerAnArchiveScan() {
        assertThat(lookup.find(app, Map.of("mutable", A, "short", A + "@sha256:bad",
                "empty-tag", B.replace(":main", "") + "@" + DIGEST_B))).isEmpty();
        verifyNoInteractions(mapper);
    }

    @Test
    void sqlScopeIncludesOnlySuccessfulRunsInTheSameTenantClusterAndNamespace() {
        for (String name : List.of("mine", "admin", "tenant", "cluster", "namespace", "failed", "unrelated", "retired")) {
            run(name, 1, SOURCES);
        }
        db.update("update platform_pipeline_run set namespace_retired = true where id = 'retired'");
        db.update("update platform_pipeline_run set tenant_id = null where id = 'admin'");
        db.update("update platform_pipeline_run set tenant_id = 'other' where id = 'tenant'");
        db.update("update platform_pipeline_run set cluster_id = 'other' where id = 'cluster'");
        db.update("update platform_pipeline_run set namespace = 'other' where id = 'namespace'");
        db.update("update platform_pipeline_run set status = 'FAILED' where id = 'failed'");
        db.update("update platform_pipeline_run set artifacts_json = '[]' where id = 'unrelated'");
        assertThat(mapper.listArtifactSources("t", "c", "dev", List.of(DIGEST_A)))
                .extracting(PlatformPipelineRun::getRunName).containsExactly("mine");
        assertThat(mapper.listArtifactSources(null, "c", "dev", List.of(DIGEST_A)))
                .extracting(PlatformPipelineRun::getRunName).containsExactly("admin");
        assertThat(mapper.listArtifactSources("t", "c", "dev", List.of())).isEmpty();
    }

    @Test
    void repeatedBuildsOfTheSameCommitPreferFullMessagesAndIgnoreUnrelatedBranchesOfTheCanvas() {
        run("full", 1, SOURCES);
        run("title", 2, SOURCES.replace("message", "subject").replace(SHA_B, "3".repeat(40)));
        Map<String, String> images = Map.of("api", A + "@" + DIGEST_A, "web", B + "@" + DIGEST_B);
        Map<String, ReleaseArtifactLookup.Match> matches = lookup.find(app, images);
        assertThat(matches).containsOnlyKeys("api");
        assertThat(matches.get("api").run().getRunName()).isEqualTo("full");
        run("another-repo", 3, SOURCES.replace("repo-a", "repo-other"));
        assertThat(lookup.find(app, images)).isEmpty();
    }

    @Test
    void anExactImageWithUnverifiableSourcesCannotResolveAnAmbiguousOrigin() {
        run("confirmed", 1, SOURCES);
        run("unknown", 2, "invalid json");
        assertThat(lookup.find(app, Map.of("api", A + "@" + DIGEST_A))).isEmpty();
        db.update("update platform_pipeline_run set source_json = ?, canvas_json = null where id = 'unknown'", SOURCES);
        assertThat(lookup.find(app, Map.of("api", A + "@" + DIGEST_A))).isEmpty();
    }
}
