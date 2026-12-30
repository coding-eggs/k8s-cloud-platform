package com.coding.platformapi.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.data.models.auth.PlatformTenant;
import com.coding.data.models.system.PlatformComponentOperation;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.components.ComponentRecipeCatalog;
import com.coding.platformapi.components.ReleaseSpec;
import com.coding.platformapi.models.ComponentApplyRequest;
import com.coding.platformapi.models.ObjectStorageBucketRef;
import com.coding.platformapi.models.ObjectStorageBucketView;
import com.coding.platformapi.models.OtelInstallRequest;
import com.coding.platformapi.models.TempoStorageConfig;
import com.coding.platformapi.services.ObjectStorageService;
import com.coding.platformapi.services.TenantService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.json.JsonMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 从表单到快照再到 Tempo Chart，验证桶绑定和凭据发放使用同一条台账。 */
class ComponentSnapshotTest {
    private static final String PLATFORM = "PLATFORM";
    private final ComponentRecipe recipe = new ComponentRecipeCatalog().recipeOf("otel-operator", "MANAGEMENT");
    private final ObjectStorageService storage = mock();
    private final TenantService tenants = mock();
    private final OtelInstallHandler handler = new OtelInstallHandler(mock(), storage, tenants, null, mock());
    private final ObjectMapper json = new ObjectMapper();

    /** 新建的同名桶排在旧桶之前，模拟未指定租户时错误命中另一条台账。 */
    @BeforeEach
    void prepareBuckets() {
        ObjectStorageBucketView a = bucket("a", "tenant-a", "t-b21d6bfe-tempo");
        ObjectStorageBucketView b = bucket("b", "tenant-b", "t-b21d6bff-tempo");
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("tenant-a");
        tenant.setName("default");
        when(tenants.list()).thenReturn(List.of(tenant));
        when(storage.s3Endpoint("c1")).thenReturn("http://s3:8333");
        when(storage.listBuckets("c1", null)).thenReturn(List.of(b, a));
        when(storage.listBuckets("c1", "tenant-a")).thenReturn(List.of(a));
        when(storage.listBuckets("c1", "tenant-b")).thenReturn(List.of(b));
        when(storage.issueCredential(any(), eq("admin"))).thenReturn(new ObjectCredentialDTO("fixture-id", "fixture-key"));
    }

    private static ObjectStorageBucketView bucket(String id, String tenant, String name) {
        ObjectStorageBucketView row = new ObjectStorageBucketView();
        row.setId(id);
        row.setClusterId("c1");
        row.setTenantId(tenant);
        row.setBucket(name);
        row.setStatus("ACTIVE");
        return row;
    }

    /** 首装使用默认租户，不从集群中随意取另一个租户的同名桶。 */
    @Test
    void initialInstallUsesDefaultTenantAndSavesBinding() {
        Map<String, Object> saved = render(new TempoStorageConfig(), Map.of(), false);
        assertBinding(saved, "a", "tempo", "t-b21d6bfe-tempo");
    }

    /** 升级和失败后的重试都只能为已绑定的原桶发证。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void keepsTenantAndBucketOnReplay(boolean failed) {
        Map<String, Object> saved = render(null, previous(), failed);
        assertBinding(saved, "a", "tempo", "t-b21d6bfe-tempo");
    }

    /** 更改逻辑名时在原归属租户内选桶，并只把真实桶名交给 Helm。 */
    @Test
    void changingNameKeepsOwnerAndUsesNewBucket() {
        ObjectStorageBucketView other = bucket("renamed", "tenant-a", "t-b21d6bfe-traces");
        when(storage.listBuckets("c1", null)).thenReturn(List.of(
                bucket("other", "tenant-b", "t-b21d6bff-traces"), other));
        when(storage.listBuckets("c1", "tenant-a")).thenReturn(List.of(other));
        TempoStorageConfig change = new TempoStorageConfig();
        change.setBucketName("traces");
        assertBinding(render(change, previous(), false), "renamed", "traces", "t-b21d6bfe-traces");
    }

    /** 新租户明确指定时，只为该租户创建一次，并保存发证所用的桶 ID。 */
    @Test
    void createsWithinExplicitTenantAndRecordsNewId() {
        TempoStorageConfig selection = new TempoStorageConfig();
        selection.setBucketName("traces");
        selection.setTenantId("tenant-a");
        when(storage.createBucket(any(), eq("admin"))).thenReturn(bucket("new", "tenant-a", "t-b21d6bfe-traces"));

        JsonNode result = json.valueToTree(render(selection, Map.of(), false));

        assertThat(result.at("/__platform/otel/tempoStorage/bucketId").asText()).isEqualTo("new");
        assertThat(result.at("/platform-tempo/tempo/storage/trace/s3/bucket").asText()).isEqualTo("t-b21d6bfe-traces");
        verify(storage).createBucket(argThat(body ->
                "tenant-a".equals(body.getTenantId()) && "traces".equals(body.getName())), eq("admin"));
        verify(storage).issueCredential(argThat(ref -> "new".equals(ref.getBucketId())),
                eq("admin"));
    }

    /** 原桶已删除、被同名重建、非活动或身份不匹配时，禁止创建空桶或为替代桶发证。 */
    @ParameterizedTest
    @ValueSource(strings = {"gone", "recreated", "deleting", "cluster", "tenant", "name"})
    void rejectsLostBindingBeforeCreatingOrIssuing(String change) {
        ObjectStorageBucketView current = bucket("a", "tenant-a", "t-b21d6bfe-tempo");
        switch (change) {
            case "recreated" -> current.setId("replacement");
            case "deleting" -> current.setStatus("DELETING");
            case "cluster" -> current.setClusterId("different");
            case "tenant" -> current.setTenantId("tenant-b");
            case "name" -> current.setBucket("t-b21d6bfe-other");
            default -> assertThat(change).isEqualTo("gone");
        }
        when(storage.listBuckets("c1", "tenant-a")).thenReturn("gone".equals(change) ? List.of() : List.of(current));

        assertThatThrownBy(() -> render(null, previous(), false))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("桶");
        verify(storage, never()).createBucket(any(), any());
        verify(storage, never()).issueCredential(any(), any());
    }

    /** 平台快照缺少身份字段不能退回首次安装或默认租户。 */
    @ParameterizedTest
    @ValueSource(strings = {"tenantId", "bucketId", "bucketName", "source"})
    void refusesIncompleteBinding(String missing) {
        Map<String, Object> fields = new HashMap<>(Map.of("source", PLATFORM, "bucketId", "a",
                "tenantId", "tenant-a", "bucketName", "tempo"));
        fields.remove(missing);

        assertThatThrownBy(() -> render(null, Map.of("otel", Map.of("tempoStorage", fields)), false))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("桶");
        verify(storage, never()).createBucket(any(), any());
        verify(storage, never()).issueCredential(any(), any());
    }

    /** 没有默认租户且存在多个候选时，不能按查询顺序分配归属。 */
    @Test
    void refusesArbitraryTenantWhenDefaultIsMissing() {
        PlatformTenant a = new PlatformTenant();
        a.setId("tenant-a");
        a.setName("a");
        PlatformTenant b = new PlatformTenant();
        b.setId("tenant-b");
        b.setName("b");
        when(tenants.list()).thenReturn(List.of(a, b));
        assertThatThrownBy(() -> render(new TempoStorageConfig(), Map.of(), false))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("租户");
        verify(storage, never()).createBucket(any(), any());
        verify(storage, never()).issueCredential(any(), any());
    }

    /** 已有外部桶按实际名称重放，不查询租户桶、不保存或复制平台桶标识。 */
    @Test
    void externalStorageDoesNotUsePlatformBinding() {
        Map<String, Object> saved = Map.of("otel", Map.of("tempoStorage", Map.of(
                "source", "EXTERNAL", "bucketName", "t-b21d6bfe-traces", "endpoint", "s3.example:443",
                "credentialSecret", Map.of("namespace", "monitor", "name", "existing"), "plaintext", false)));
        JsonNode result = json.valueToTree(render(null, saved, false));
        JsonNode fields = result.at("/__platform/otel/tempoStorage");
        assertThat(fields.path("bucketName").asText()).isEqualTo("t-b21d6bfe-traces");
        assertThat(fields.has("bucket") || fields.has("bucketId") || fields.has("tenantId")).isFalse();
        assertThat(result.at("/platform-tempo/tempo/storage/trace/s3/bucket").asText()).isEqualTo("t-b21d6bfe-traces");
        verifyNoInteractions(storage, tenants);
    }

    /** 绑定 ID 不属于接口输入。伪造 ID 不能改变回放时的凭据目标。 */
    @Test
    void cannotSelectBucketByForgingAnInternalId() {
        JsonMapper mapper = JsonMapper.builder().build();
        TempoStorageConfig form = mapper.readValue("""
                {"source":"PLATFORM","tenantId":"tenant-a","bucketName":"tempo","bucketId":"b"}
                """, TempoStorageConfig.class);
        assertThat(form.getBucketId()).isNull();
        assertThat(mapper.writeValueAsString(form)).doesNotContain("bucketId");
        assertBinding(render(form, previous(), false), "a", "tempo", "t-b21d6bfe-tempo");
    }

    /** 快照和客户端都只有一个可填写的桶名，平台生成的物理名只供本次发版。 */
    private void assertBinding(Map<String, Object> saved, String id, String name, String physical) {
        JsonNode result = json.valueToTree(saved);
        JsonNode fields = result.at("/__platform/otel/tempoStorage");
        assertThat(fields.path("bucketId").asText()).isEqualTo(id);
        assertThat(fields.path("tenantId").asText()).isEqualTo("tenant-a");
        assertThat(fields.path("bucketName").asText()).isEqualTo(name);
        assertThat(fields.has("bucket")).isFalse();
        assertThat(result.at("/platform-tempo/tempo/storage/trace/s3/bucket").asText()).isEqualTo(physical);
        assertThat(result.toString()).doesNotContain("fixture-id", "fixture-key");
        ArgumentCaptor<ObjectStorageBucketRef> ref = ArgumentCaptor.captor();
        verify(storage).issueCredential(ref.capture(), eq("admin"));
        assertThat(ref.getValue().getBucketId()).isEqualTo(id);
        verify(storage, never()).createBucket(any(), any());
    }

    private static Map<String, Object> previous() {
        return Map.of("otel", Map.of("tempoStorage", Map.of("source", PLATFORM, "bucketId", "a",
                "tenantId", "tenant-a", "bucketName", "tempo")));
    }

    /** 验证表单、渲染及快照阶段均未发证，然后模拟工作线程准备 Secret。 */
    private Map<String, Object> render(TempoStorageConfig change, Map<String, Object> saved, boolean failed) {
        ComponentAction action = failed || saved.isEmpty() ? ComponentAction.INSTALL : ComponentAction.UPGRADE;
        ComponentApplyRequest request = new ComponentApplyRequest("c1", "otel-operator", action.name(), null, Map.of());
        if (change != null) {
            OtelInstallRequest otel = new OtelInstallRequest();
            otel.setTempoStorage(change);
            request.setOtel(otel);
        }
        PlatformComponentOperation last = saved.isEmpty() ? null : new PlatformComponentOperation();
        InstallHistory history = new InstallHistory(failed ? null : last, last, saved);
        InstallForm form = new InstallForm(request, "admin", recipe, action, history, Map.of(), null);
        ComponentInstallHandler.Prepared prepared = handler.afterStorage(form);
        List<ReleaseSpec> releases = prepared.resolveValues(recipe.releases(),
                new HashMap<>(Map.of("cluster.name", "test-cluster")));
        Map<String, Object> platform = new HashMap<>();
        prepared.writeSnapshot(platform);
        verify(storage, never()).issueCredential(any(), any());
        prepared.beforeInstall(releases);
        ReleaseSpec tempo = releases.stream().filter(r -> "platform-tempo".equals(r.releaseName()))
                .findFirst().orElseThrow();
        return Map.of("__platform", platform, tempo.releaseName(), tempo.contractValues());
    }
}
