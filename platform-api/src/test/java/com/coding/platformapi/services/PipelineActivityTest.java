package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.PipelineDTO;
import com.coding.common.security.AuthContext;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformPipelineMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.platformapi.k8s.K8sPipelineClient;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import tools.jackson.databind.json.JsonMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 验证流水线触发时间与最近构建记录的选择。 */
class PipelineActivityTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private final NamespaceAccessGuard access = mock();
    private final AuthContext auth = mock();
    private final PlatformTenantNamespaceMapper allocations = mock();
    private final ClusterService clusters = mock();
    private final K8sPipelineClient k8s = mock();
    private PipelineService service;
    private PlatformPipelineMapper pipelines;
    private JdbcTemplate db;

    /** 为本组查询构造 H2 测试表和所需的持久化环境，表结构只服务于这里覆盖的场景。 */
    @BeforeEach
    void setUp() throws Exception {
        DriverManagerDataSource ds =
                new DriverManagerDataSource("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
        db = new JdbcTemplate(ds);
        db.execute("""
                create table platform_pipeline (
                    id varchar primary key, cluster_id varchar, namespace varchar, name varchar,
                    description varchar, canvas_json text, created_by varchar, created_at timestamp, updated_at timestamp)
                """);
        db.execute("""
                create table platform_pipeline_run (namespace_retired boolean default false,
                    pipeline_id varchar, cluster_id varchar, namespace varchar, run_name varchar primary key,
                    status varchar, deploy_status varchar, created_at int, id varchar,
                    source_json text, canvas_json text, masked_nodes_json text)
                """);
        db.update("""
                insert into platform_pipeline (id, cluster_id, namespace, name, canvas_json) values
                ('a', 'c1', 'dev', 'a', 'canvas-a'), ('b', 'c1', 'dev', 'b', 'canvas-b'),
                ('idle', 'c1', 'dev', 'idle', 'canvas-idle'), ('empty', 'c1', 'dev', 'empty', 'canvas-empty'),
                ('c', 'c2', 'dev', 'c', 'canvas-c'), ('d', 'c2', 'prod', 'd', 'canvas-d')
                """);
        db.update("""
                insert into platform_pipeline_run (pipeline_id,cluster_id,namespace,run_name,status,deploy_status,created_at) values
                ('a', 'c1', 'dev', 'old-running', 'RUNNING', 'WAITING', 1),
                ('a', 'c1', 'dev', 'new-done', 'SUCCEEDED', 'SUCCEEDED', 2),
                ('a', 'c2', 'dev', 'wrong-cluster', 'RUNNING', null, 3),
                ('a', 'c1', 'prod', 'wrong-namespace', 'RUNNING', null, 4),
                ('b', 'c1', 'dev', 'parallel-1', 'RUNNING', null, 1),
                ('b', 'c1', 'dev', 'parallel-2', 'RUNNING', 'WAITING', 2),
                ('b', 'c1', 'dev', 'pending', 'SUCCEEDED', 'WAITING', 3),
                ('b', 'c1', 'dev', 'deploy', 'SUCCEEDED', 'DEPLOYING', 4),
                ('idle', 'c1', 'dev', 'failed', 'FAILED', 'WAITING', 1),
                ('idle', 'c1', 'dev', 'cancelled', 'CANCELLED', 'DEPLOYING', 2),
                ('idle', 'c1', 'dev', 'succeeded', 'SUCCEEDED', null, 3),
                ('idle', 'c1', 'dev', 'deploy-failed', 'SUCCEEDED', 'FAILED', 4),
                ('c', 'c2', 'dev', 'one-deploy', 'SUCCEEDED', 'DEPLOYING', 1),
                ('d', 'c2', 'prod', 'one-pending', 'SUCCEEDED', 'WAITING', 1),
                ('deleted', 'c1', 'dev', 'orphan', 'RUNNING', null, 1)
                """);
        db.update("update platform_pipeline_run set id = run_name");
        SqlSessionFactoryBean factory = new SqlSessionFactoryBean();
        factory.setDataSource(ds);
        factory.setMapperLocations(new ClassPathResource("mapper/system/PlatformPipelineMapper.xml"));
        pipelines = new SqlSessionTemplate(factory.getObject()).getMapper(PlatformPipelineMapper.class);
        service = new PipelineService(pipelines, access, k8s, auth, mock(), mock(), allocations, clusters);
    }

    private static PlatformTenantNamespace pair(String cluster, String namespace) {
        PlatformTenantNamespace pair = new PlatformTenantNamespace();
        pair.setClusterId(cluster);
        pair.setNamespace(namespace);
        return pair;
    }

    @Test
    void lastBuildUsesTheLatestTriggerInTheSameLocationEvenIfItFailedOrIsStillRunning() {
        db.update("update platform_pipeline_run set source_json = ?", """
                [{"nodeId":"repo","revision":"old-or-wrong-location"}]
                """);
        db.update("update platform_pipeline_run set source_json = ? where run_name = 'new-done'", """
                [{"nodeId":"repo","revision":"feature/login","kind":"pinned","message":"不返回提交正文"}]
                """);
        db.update("update platform_pipeline_run set created_at = 6, source_json = ? where run_name = 'parallel-2'", """
                [{"nodeId":"api","revision":"release/v2","kind":"branch"},{"nodeId":"web","revision":"v2.0","kind":"tag"}]
                """);
        db.update("update platform_pipeline_run set created_at = 4, id = 'zz', source_json = ? where run_name = 'failed'", """
                [{"nodeId":"repo","revision":"","kind":"pinned"}]
                """);
        PipelineDTO query = new PipelineDTO();
        query.setClusterId("c1");
        query.setNamespace("dev");
        List<PipelineDTO> rows = service.list(query);
        assertThat(rows.getFirst().getLastBuildRefs()).containsExactly(new PipelineDTO.BuildRef("repo", "feature/login", "pinned"));
        assertThat(JSON.writeValueAsString(rows)).doesNotContain("不返回提交正文", "old-or-wrong-location");
        assertThat(rows.get(1).getLastBuildRefs()).containsExactly(
                new PipelineDTO.BuildRef("api", "release/v2", "branch"), new PipelineDTO.BuildRef("web", "v2.0", "tag"));
        assertThat(rows.get(2).getLastBuildRefs()).isNullOrEmpty();
        assertThat(rows.get(3).getLastBuildRefs()).containsExactly(new PipelineDTO.BuildRef("repo", "", "default"));
        query.setActivityOnly(true);
        assertThat(service.list(query)).filteredOn(row -> row.getId().equals("b")).singleElement()
                .satisfies(row -> assertThat(row.getLastBuildRefs()).isEqualTo(rows.get(1).getLastBuildRefs()));
        assertThat(pipelines.listLatestBuilds(List.of())).isEmpty();
        verifyNoInteractions(k8s);
    }

    @Test
    void olderBuildUsesItsOwnCanvasWithoutMaskedNodesAndCorruptDataDoesNotBreakOtherRows() {
        db.update("update platform_pipeline_run set canvas_json = ?, masked_nodes_json = ? where run_name = 'new-done'", """
                {"nodes":[{"id":"a","type":"git","config":{"revision":"dev"}},
                          {"id":"b","type":"git","config":{"revision":"masked"}},
                          {"id":"push","type":"image"}]}
                """, "[\"b\"]");
        db.update("update platform_pipeline_run set source_json = 'invalid', canvas_json = 'bad' where run_name = 'deploy'");
        PipelineDTO query = new PipelineDTO();
        query.setClusterId("c1");
        query.setNamespace("dev");
        List<PipelineDTO> rows = service.list(query);
        assertThat(rows.get(0).getLastBuildRefs()).containsExactly(new PipelineDTO.BuildRef("a", "dev", ""));
        assertThat(rows.get(1).getLastBuildRefs()).isNullOrEmpty();
        assertThat(rows.get(2).getLastBuildRefs()).isNullOrEmpty();
    }

    @Test
    void fullListCountsAllConcurrentWorkOnceAndIncludesZeroesForIdleRows() {
        PipelineDTO query = new PipelineDTO();
        query.setClusterId("c1");
        query.setNamespace("dev");
        List<PipelineDTO> rows = service.list(query);
        verify(access).assertAccessible("c1", "dev");
        assertThat(rows).extracting(PipelineDTO::getId, PipelineDTO::getRunningCount,
                PipelineDTO::getWaitingDeployCount, PipelineDTO::getDeployingCount, PipelineDTO::getActiveRunName)
                .containsExactly(tuple("a", 1L, 0L, 0L, "old-running"), tuple("b", 2L, 1L, 1L, null),
                        tuple("empty", 0L, 0L, 0L, null), tuple("idle", 0L, 0L, 0L, null));
        assertThat(rows.getFirst().getCanvasJson()).isEqualTo("canvas-a");
        verifyNoInteractions(k8s);
    }

    @Test
    void tenantPollingUsesExactlyTheVisiblePairsAndSkipsDefinitionsAndClusterMetadata() {
        PipelineDTO query = JSON.readValue("""
                {"tenantId":"requested","activityOnly":true}
                """, PipelineDTO.class);
        when(auth.effectiveTenantId("requested")).thenReturn("tenant");
        when(allocations.listActiveByTenant("tenant")).thenReturn(List.of(
                pair("c1", "dev"), pair("c1", "dev"), pair("c2", "prod")));
        // 即便没有画布列，轮询仍应能独立完成。
        db.execute("alter table platform_pipeline drop column canvas_json");
        List<PipelineDTO> rows = service.list(query);
        assertThat(rows).extracting(PipelineDTO::getId).containsExactlyInAnyOrder("a", "b", "d");
        PipelineDTO one = rows.stream().filter(row -> "a".equals(row.getId())).findFirst().orElseThrow();
        assertThat(JSON.readTree(JSON.writeValueAsString(one))).isEqualTo(JSON.readTree("""
                {"id":"a","runningCount":1,"waitingDeployCount":0,"deployingCount":0,"activeRunName":"old-running"}
                """));
        query.setClusterId("c2");
        assertThat(service.list(query)).singleElement().satisfies(row -> {
            assertThat(row.getWaitingDeployCount()).isEqualTo(1L);
            assertThat(row.getActiveRunName()).isEqualTo("one-pending");
        });
        when(allocations.listActiveByTenant("tenant")).thenReturn(List.of());
        assertThat(service.list(query)).isEmpty();
        assertThat(pipelines.listActivity(List.of())).isEmpty();
        verifyNoInteractions(clusters, k8s);
    }

    @Test
    void fullListAndPollingRespectTheSameScopeAndAnExplicitNamespaceStillRequiresAccess() {
        PipelineDTO query = new PipelineDTO();
        when(auth.effectiveTenantId(null)).thenReturn("tenant");
        when(allocations.listActiveByTenant("tenant")).thenReturn(List.of(pair("c2", "dev")));
        assertThat(service.list(query)).extracting(PipelineDTO::getId).containsExactly("c");
        query.setActivityOnly(true);
        assertThat(service.list(query)).singleElement().satisfies(row -> {
            assertThat(row.getId()).isEqualTo("c");
            assertThat(row.getDeployingCount()).isEqualTo(1L);
            assertThat(row.getActiveRunName()).isEqualTo("one-deploy");
        });
        when(auth.effectiveTenantId(null)).thenReturn(null);
        assertThat(service.list(query)).extracting(PipelineDTO::getId).containsExactlyInAnyOrder("a", "b", "c", "d");
        query.setClusterId("c1");
        query.setNamespace("dev");
        doThrow(new CloudPlatformException(403, "无权访问")).when(access).assertAccessible("c1", "dev");
        assertThatThrownBy(() -> service.list(query)).isInstanceOf(CloudPlatformException.class);
    }
}
