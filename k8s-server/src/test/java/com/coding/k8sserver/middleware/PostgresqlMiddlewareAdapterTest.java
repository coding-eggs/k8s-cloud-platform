package com.coding.k8sserver.middleware;

import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareScaleRequestDTO;
import io.fabric8.kubernetes.api.model.GenericKubernetesResource;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证 Postgresql 实例配置到中间件资源定义的映射。 */
class PostgresqlMiddlewareAdapterTest {

    private final PostgresqlMiddlewareAdapter adapter = new PostgresqlMiddlewareAdapter();

    private MiddlewareCreateRequestDTO req(String mode, int replicas) {
        MiddlewareCreateRequestDTO r = new MiddlewareCreateRequestDTO();
        r.setInstanceId("mwi_1");
        r.setClusterId("c1");
        r.setCode("postgresql");
        r.setMode(mode);
        r.setNamespace("demo");
        r.setName("mw-postgresql-abc12345");
        r.setReplicas(replicas);
        r.setCpuRequest("500m");
        r.setCpuLimit("2");
        r.setMemoryRequest("1Gi");
        r.setMemoryLimit("4Gi");
        r.setStorageSize("20Gi");
        return r;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> spec(GenericKubernetesResource res) {
        return (Map<String, Object>) res.getAdditionalProperties().get("spec");
    }

    @Test
    void singleBuildsOneInstance() {
        List<MiddlewareAdapter.CrSpec> out = adapter.buildCreate(req("SINGLE", 3));

        assertThat(out).hasSize(1);
        GenericKubernetesResource res = out.get(0).resource();
        assertThat(res.getApiVersion()).isEqualTo("postgresql.cnpg.io/v1");
        assertThat(res.getKind()).isEqualTo("Cluster");
        assertThat(spec(res)).containsEntry("instances", 1);
    }

    /** 实例镜像显式钉死：operator 默认值在 ghcr.io，走平台 Harbor 的环境拉不到 */
    @Test
    void instanceImageIsPinnedExplicitly() {
        GenericKubernetesResource res = adapter.buildCreate(req("SINGLE", 1)).get(0).resource();

        assertThat(spec(res)).containsEntry("imageName",
                "ghcr.io/cloudnative-pg/postgresql:18.2");
    }

    @Test
    void instanceImageGoesThroughPlatformRegistry() {
        MiddlewareCreateRequestDTO r = req("SINGLE", 1);
        r.setImageRegistryHost("harbor.example.com");
        GenericKubernetesResource res = adapter.buildCreate(r).get(0).resource();

        assertThat(spec(res)).containsEntry("imageName",
                "harbor.example.com/ghcr.io/cloudnative-pg/postgresql:18.2");
    }

    @Test
    void haEnforcesThreeInstances() {
        assertThat(spec(adapter.buildCreate(req("HA", 2)).get(0).resource())).containsEntry("instances", 3);
        assertThat(spec(adapter.buildCreate(req("HA", 5)).get(0).resource())).containsEntry("instances", 5);
    }

    @Test
    void storageAndResourcesAreRendered() {
        GenericKubernetesResource res = adapter.buildCreate(req("HA", 3)).get(0).resource();
        @SuppressWarnings("unchecked")
        Map<String, Object> storage = (Map<String, Object>) spec(res).get("storage");
        assertThat(storage).containsEntry("size", "20Gi");
        assertThat((Map<String, Object>) spec(res).get("resources")).isNotNull();
    }

    @Test
    void explicitStorageClassIsRendered() {
        MiddlewareCreateRequestDTO r = req("SINGLE", 1);
        r.setStorageClass("fast-ssd");

        @SuppressWarnings("unchecked")
        Map<String, Object> storage =
                (Map<String, Object>) spec(adapter.buildCreate(r).get(0).resource()).get("storage");
        assertThat(storage).containsEntry("storageClass", "fast-ssd");
    }

    @Test
    void operatorGeneratesCredentials() {
        // CNPG 生成 <cr>-app，平台不写口令 Secret
        assertThat(adapter.usesPlatformPassword()).isFalse();
        assertThat(adapter.buildCreate(req("SINGLE", 1)).get(0).resource()
                .getAdditionalProperties().toString()).doesNotContain("-credentials");
    }

    @Test
    void scalingSingleToMoreInstancesIsRejected() {
        GenericKubernetesResource live = adapter.buildCreate(req("SINGLE", 1)).get(0).resource();
        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setMode("SINGLE");
        scale.setReplicas(3);

        assertThatThrownBy(() -> adapter.applyScale(live, PostgresqlMiddlewareAdapter.CRD, scale))
                .hasMessageContaining("单实例形态不支持调整节点数");
    }

    @Test
    void scalingHaUpdatesInstancesAndResources() {
        GenericKubernetesResource live = adapter.buildCreate(req("HA", 3)).get(0).resource();
        MiddlewareScaleRequestDTO scale = new MiddlewareScaleRequestDTO();
        scale.setMode("HA");
        scale.setReplicas(5);
        scale.setCpuRequest("1");

        adapter.applyScale(live, PostgresqlMiddlewareAdapter.CRD, scale);

        assertThat(spec(live)).containsEntry("instances", 5);
        @SuppressWarnings("unchecked")
        Map<String, Object> requests =
                (Map<String, Object>) ((Map<String, Object>) spec(live).get("resources")).get("requests");
        assertThat(requests).containsEntry("cpu", "1");
    }

    @Test
    void selectorsUseCnpgLabels() {
        // initdb/join 的 Job Pod 也带 cnpg.io/cluster：状态必须再按 podRole=instance 过滤
        assertThat(adapter.statusSelector("mw-pg-x", "Cluster"))
                .isEqualTo("cnpg.io/cluster=mw-pg-x,cnpg.io/podRole=instance");
        assertThat(adapter.pvcSelector("mw-pg-x", "mwi_1")).isEqualTo("cnpg.io/cluster=mw-pg-x");
        assertThat(adapter.desiredPods(adapter.buildCreate(req("HA", 3)).get(0).resource(), "Cluster"))
                .isEqualTo(3);
    }

    /**
     * 2026-10-27 用户实报：拿平台给的默认账号（{@code app}）`CREATE DATABASE` 报
     * `permission denied to create database` —— CNPG 的应用账号不是 superuser，也没 CREATEDB。
     *
     * <p>用户明确「实例是租户自己建的，就给最高权限」：默认账号直接 SUPERUSER
     * （SUPERUSER 已含 CREATEDB/CREATEROLE），不再逐项补。
     */
    @Test
    void appUserIsSuperuserAtBootstrap() {
        GenericKubernetesResource res = adapter.buildCreate(req("SINGLE", 1)).get(0).resource();

        @SuppressWarnings("unchecked")
        Map<String, Object> bootstrap = (Map<String, Object>) spec(res).get("bootstrap");
        assertThat(bootstrap).as("实例必须带 bootstrap.initdb").isNotNull();

        @SuppressWarnings("unchecked")
        Map<String, Object> initdb = (Map<String, Object>) bootstrap.get("initdb");
        // 库名与属主写死成 app：下面那条 ALTER ROLE 的对象必须与 operator 生成的应用账号一致
        assertThat(initdb).containsEntry("database", "app").containsEntry("owner", "app");
        assertThat(initdb.get("postInitSQL"))
                .isEqualTo(List.of("ALTER ROLE app SUPERUSER;"));
    }
}
