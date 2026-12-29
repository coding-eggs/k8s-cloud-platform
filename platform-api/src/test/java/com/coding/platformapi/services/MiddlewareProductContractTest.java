package com.coding.platformapi.services;

import com.coding.common.components.cache.RedisJsonCache;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.middleware.MiddlewareConnectionDTO;
import com.coding.common.models.middleware.MiddlewareCreateRequestDTO;
import com.coding.common.models.middleware.MiddlewareIndexRequestDTO;
import com.coding.common.models.middleware.MiddlewareOperatorStatusDTO;
import com.coding.common.models.objectstorage.ObjectCredentialDTO;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareInstanceMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperationMapper;
import com.coding.data.mapper.system.PlatformMiddlewareOperatorMapper;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.PlatformMiddlewareInstance;
import com.coding.data.models.system.PlatformMiddlewareOperation;
import com.coding.platformapi.images.ImageRegistry;
import com.coding.platformapi.images.ImageRegistryService;
import com.coding.platformapi.k8s.K8sMiddlewareClient;
import com.coding.platformapi.metrics.MetricsService;
import com.coding.platformapi.middleware.MiddlewareCatalog;
import com.coding.platformapi.models.ComponentFlagDTO;
import com.coding.platformapi.models.MiddlewareCreateRequest;
import com.coding.platformapi.models.MiddlewareDeleteRequest;
import com.coding.platformapi.models.MiddlewareScaleRequest;
import com.coding.platformapi.models.ObjectStorageBucketView;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 通过平台入口核对产品差异、操作副作用和拆分前的失败边界。 */
class MiddlewareProductContractTest {

    private final PlatformMiddlewareInstanceMapper instances = mock(PlatformMiddlewareInstanceMapper.class);
    private final PlatformMiddlewareOperationMapper operations = mock(PlatformMiddlewareOperationMapper.class);
    private final PlatformMiddlewareOperatorMapper operators = mock(PlatformMiddlewareOperatorMapper.class);
    private final K8sMiddlewareClient client = mock(K8sMiddlewareClient.class);
    private final StorageClassService storageClasses = mock(StorageClassService.class);
    private final PlatformTenantNamespaceMapper allocations = mock(PlatformTenantNamespaceMapper.class);
    private final RedisJsonCache cache = mock(RedisJsonCache.class);
    private final MetricsService metricsService = mock(MetricsService.class);
    private final ObjectStorageService objectStorage = mock(ObjectStorageService.class);
    private final ClusterComponentService components = mock(ClusterComponentService.class);

    private final MiddlewareCatalog catalog = new MiddlewareCatalog();

    private final ImageRegistryService imageRegistry = mock(ImageRegistryService.class);

    private final ApplicationReferenceGuard referenceGuard = mock(ApplicationReferenceGuard.class);

    private final ClusterService clusterService = mock(ClusterService.class);

    private final MiddlewareExposeService expose = mock(MiddlewareExposeService.class);
    private final MiddlewareService service = new MiddlewareService(
            instances, operations, operators, client, catalog,
            JsonMapper.builder().build(), storageClasses, allocations, cache, metricsService,
            objectStorage, components, referenceGuard, imageRegistry,
            expose, clusterService, Mockito.mock(MiddlewareOwnership.class),
            new ComponentFeatureGuard(components),
            MiddlewareTestProducts.products(instances, objectStorage, components));

    @BeforeEach
    void prepareTenant() {
        when(instances.insert(any())).thenReturn(1);
        when(instances.updateById(any())).thenReturn(1);
        when(operations.updateById(any())).thenReturn(1);
        when(allocations.selectByTenantClusterNs("t1", "c1", "demo")).thenReturn(new PlatformTenantNamespace());
        when(imageRegistry.resolve("c1")).thenReturn(ImageRegistry.OFFICIAL);
        doAnswer(inv -> {
            PlatformMiddlewareOperation row = inv.getArgument(0);
            assertThat(row.getStatus()).isEqualTo("PENDING");
            row.setId(7L);
            return 1;
        }).when(operations).insert(any());
    }

    /** 仅提供一个可用但未完全就绪的 Operator，验证创建沿用可用性判定。 */
    private MiddlewareCreateRequest request(String code, String mode) {
        MiddlewareOperatorStatusDTO status = new MiddlewareOperatorStatusDTO();
        status.setCode(code);
        status.setAvailable(true);
        when(client.operatorStatus(any())).thenReturn(List.of(status));
        MiddlewareCreateRequest request = new MiddlewareCreateRequest();
        request.setClusterId("c1");
        request.setNamespace("demo");
        request.setCode(code);
        request.setMode(mode);
        request.setAppId("shop");
        request.setAppNodeId("store");
        request.setObjectStorageType("CUSTOM");
        request.setObjectStorageEndpoint("https://storage.test:9000/path");
        request.setObjectStorageBucket("vectors");
        request.setObjectStorageAccessKey("test-access");
        request.setObjectStorageSecretKey("test-secret");
        return request;
    }

    /** 每种形态都应先写实例和操作，再下发并记成功。应用依赖的来源字段和密码边界保持一致。 */
    @ParameterizedTest
    @CsvSource({
            "redis,STANDALONE", "redis,SENTINEL", "redis,CLUSTER", "mysql,SINGLE", "mysql,CLUSTER",
            "kafka,CLUSTER", "elasticsearch,CLUSTER", "postgresql,SINGLE", "postgresql,HA",
            "rabbitmq,SINGLE", "rabbitmq,CLUSTER", "nacos,STANDALONE", "nacos,CLUSTER",
            "milvus,STANDALONE", "milvus,CLUSTER"
    })
    void createByProductAndMode(String code, String mode) {
        MiddlewareCreateRequest req = request(code, mode);
        when(client.create(eq(code), any())).thenReturn(true);
        assertThat(service.create(req, "alice", "t1")).isEqualTo(7L);

        ArgumentCaptor<MiddlewareCreateRequestDTO> sent = ArgumentCaptor.forClass(MiddlewareCreateRequestDTO.class);
        ArgumentCaptor<PlatformMiddlewareInstance> saved = ArgumentCaptor.forClass(PlatformMiddlewareInstance.class);
        ArgumentCaptor<PlatformMiddlewareOperation> finished =
                ArgumentCaptor.forClass(PlatformMiddlewareOperation.class);
        InOrder order = inOrder(instances, operations, client, storageClasses);
        if ("nacos".equals(code)) {
            order.verify(instances).selectByCluster("c1", code);
            verify(client, never()).operatorStatus(any());
        } else {
            order.verify(client).operatorStatus(any());
        }
        // 未指定容量时只有 Redis、Nacos 可以跳过存储类校验。
        if (List.of("redis", "nacos").contains(code)) {
            verifyNoInteractions(storageClasses);
        } else {
            order.verify(storageClasses).requireAvailable("c1", null, "创建中间件存储卷");
        }
        order.verify(instances).insert(saved.capture());
        order.verify(operations).insert(any());
        order.verify(client).create(eq(code), sent.capture());
        order.verify(operations).updateById(finished.capture());
        assertThat(finished.getValue().getStatus()).isEqualTo("SUCCESS");
        PlatformMiddlewareInstance row = saved.getValue();
        assertThat(row.getAppId()).isEqualTo("shop");
        assertThat(row.getAppNodeId()).isEqualTo("store");
        assertThat(row.getStatus()).isEqualTo("CREATING");
        assertThat(row.getTenantId()).isEqualTo("t1");
        MiddlewareCreateRequestDTO dto = sent.getValue();
        assertThat(dto.getInstanceId()).isEqualTo(row.getId());
        assertThat(dto.getName()).isEqualTo(row.getName());
        assertThat(dto.getTenantId()).isEqualTo("t1");
        assertThat(dto.getMode()).isEqualTo(mode);
        assertThat(dto.getCode()).isEqualTo(code);
        assertThat(dto.getPassword()).isNotBlank();
        assertThat(dto.getTls()).isTrue();
        assertThat(row.getSpecJson()).doesNotContain(dto.getPassword(), "test-access", "test-secret");
        if ("milvus".equals(code)) {
            assertThat(dto.getObjectStorageEndpoint()).isEqualTo("storage.test:9000");
            assertThat(dto.getObjectStorageBucket()).isEqualTo("vectors");
        } else {
            assertThat(dto.getObjectStorageBucket()).isNull();
        }
    }

    /** 展示连接和应用注入的默认地址可能只是端点列表的一个子集，核对各产品的主地址及凭据。 */
    @ParameterizedTest
    @CsvSource({
            "redis,STANDALONE,store,6379,store-credentials,password,1",
            "redis,SENTINEL,store-master,6379,store-credentials,password,3",
            "redis,CLUSTER,store-leader,6379,store-credentials,password,2",
            "mysql,CLUSTER,store-haproxy,3306,store-secrets,root,2",
            "postgresql,HA,store-rw,5432,store-app,password,2",
            "rabbitmq,SINGLE,store,5672,store-default-user,password,2",
            "kafka,CLUSTER,store-kafka-bootstrap,9092,,,1",
            "elasticsearch,CLUSTER,store-es-http,9200,store-es-elastic-user,elastic,2",
            "nacos,STANDALONE,nacos-cs,8848,,,2",
            "milvus,STANDALONE,store-milvus,19530,store-milvus-storage,secretkey,2"
    })
    void defaultConnection(String code, String mode, String serviceName, int port,
                           String secret, String passwordKey, int count) {
        existing(code, mode);
        MiddlewareConnectionDTO view = service.connection("id", "t1");
        String host = serviceName + ".demo.svc.cluster.local";
        assertThat(view.getEndpoints()).hasSize(count);
        assertThat(view.getEndpoints().getFirst().value()).endsWith(host + ":" + port);
        assertThat(view.getInfo().getProtocol()).isEqualTo(code);
        assertThat(view.getInfo().getHost()).isEqualTo(host);
        assertThat(view.getInfo().getPort()).isEqualTo(port);
        assertThat(view.getInfo().getSecretName()).isEqualTo(secret);
        assertThat(view.getInfo().getPasswordKey()).isEqualTo(passwordKey);
        assertThat(view.getNamespace()).isEqualTo("demo");
        assertThat(view.getInstanceName()).isEqualTo("store");
    }

    private PlatformMiddlewareInstance existing(String code, String mode) {
        PlatformMiddlewareInstance row = new PlatformMiddlewareInstance();
        row.setClusterId("c1");
        row.setNamespace("demo");
        row.setTenantId("t1");
        row.setId("id");
        row.setCode(code);
        row.setMode(mode);
        row.setName("store");
        when(instances.selectAccessibleById("id", "t1")).thenReturn(row);
        return row;
    }

    /** 目录校验必须先拒绝无效请求，不能将输入错误当成处理器漏配。 */
    @Test
    void invalidProductIsRejectedBeforeResourceChecks() {
        MiddlewareCreateRequest req = request("unknown", "STANDALONE");
        assertThatThrownBy(() -> service.create(req, "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("不支持的中间件：unknown");
        verifyNoInteractions(instances, operations, client, storageClasses, objectStorage);
    }

    /** 模拟台账编码没有对应处理器，连接页只给出提示，不生成应用连接。 */
    @Test
    void legacyCodeHasNoStructuredConnection() {
        existing("legacy", "OLD");
        MiddlewareConnectionDTO view = service.connection("id", "t1");
        assertThat(view.getInfo()).isNull();
        assertThat(view.getEndpoints()).isEmpty();
        assertThat(view.getNote()).isEqualTo("该中间件暂未提供连接方式说明。");
    }

    /** 同命名空间已有 Nacos 时，先拒绝创建，不能下发或新增操作。 */
    @Test
    void rejectAnotherChartInOccupiedNamespace() {
        PlatformMiddlewareInstance row = existing("nacos", "STANDALONE");
        when(instances.selectByCluster("c1", "nacos")).thenReturn(List.of(row));
        MiddlewareCreateRequest req = request("nacos", "CLUSTER");
        assertThatThrownBy(() -> service.create(req, "alice", "t1")).hasMessageContaining("只能有一个 Nacos");
        verifyNoInteractions(operations, objectStorage, storageClasses, client);
        verify(instances, never()).insert(any());
    }

    /** R01-F05 执行面明确成功后，只保存成功结果，记账失败不能隐藏集群内的实例。 */
    @Test
    void failedSuccessWriteOnlyRetriesBookkeeping() {
        MiddlewareCreateRequest req = request("postgresql", "SINGLE");
        when(client.create(eq("postgresql"), any())).thenReturn(true);
        when(operations.updateById(any())).thenThrow(new IllegalStateException("write failed")).thenReturn(1);
        assertThat(service.create(req, "alice", "t1")).isEqualTo(7L);
        verify(client).create(eq("postgresql"), any());
        verify(operations, Mockito.times(2)).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
        verify(instances, never()).updateById(any());
    }

    @Test
    void lostCommitResponseReadsBackAnAlreadyRecordedSuccess() {
        MiddlewareCreateRequest req = request("postgresql", "SINGLE");
        when(client.create(eq("postgresql"), any())).thenReturn(true);
        when(operations.updateById(any())).thenThrow(new IllegalStateException("commit output lost")).thenReturn(0);
        PlatformMiddlewareOperation saved = new PlatformMiddlewareOperation();
        saved.setStatus("SUCCESS");
        when(operations.selectByPrimaryKey(7L)).thenReturn(saved);
        assertThat(service.create(req, "alice", "t1")).isEqualTo(7L);
        verify(client).create(eq("postgresql"), any());
        verify(operations).selectByPrimaryKey(7L);
    }

    @Test
    void persistentBookkeepingFailureDoesNotHideInstanceOrInviteAnotherCreate() {
        MiddlewareCreateRequest req = request("postgresql", "SINGLE");
        when(client.create(eq("postgresql"), any())).thenReturn(true);
        when(operations.updateById(any())).thenThrow(new IllegalStateException("write failed"));
        assertThatThrownBy(() -> service.create(req, "alice", "t1")).hasMessageContaining("集群已确认创建")
                .hasMessageNotContaining("write failed");
        verify(client).create(eq("postgresql"), any());
        verify(instances, never()).updateById(any());
        verify(operations, never()).updateById(ArgumentMatchers.argThat(op -> "FAILED".equals(op.getStatus())));
    }

    @Test
    void missingLedgerRowPreventsDispatch() {
        MiddlewareCreateRequest req = request("postgresql", "SINGLE");
        when(instances.insert(any())).thenReturn(0);
        assertThatThrownBy(() -> service.create(req, "alice", "t1")).hasMessageContaining("实例记录");
        verify(operations, never()).insert(any());
        verify(client, never()).create(eq("postgresql"), any());
    }

    @Test
    void missingOperationRowPreventsDispatch() {
        MiddlewareCreateRequest req = request("postgresql", "SINGLE");
        Mockito.doReturn(0).when(operations).insert(any());
        assertThatThrownBy(() -> service.create(req, "alice", "t1")).hasMessageContaining("操作记录");
        verify(client, never()).create(eq("postgresql"), any());
        verify(instances).updateById(ArgumentMatchers.argThat(row -> row.getDeletedAt() != null));
    }

    @Test
    void timeoutCannotTurnAnUnconfirmedCreateIntoAnInstanceFailure() {
        PlatformMiddlewareOperation op = new PlatformMiddlewareOperation();
        op.setAction("CREATE");
        op.setStatus("PENDING");
        op.setInstanceId("id");
        when(operations.selectStaleRunning(30)).thenReturn(List.of(op));
        PlatformMiddlewareInstance creating = existing("postgresql", "SINGLE");
        creating.setStatus("CREATING");
        when(instances.selectByPrimaryKey("id")).thenReturn(creating);
        service.cleanupStale(30);
        verify(operations).updateById(ArgumentMatchers.argThat(row -> "UNKNOWN".equals(row.getStatus())));
        verify(instances, never()).updateById(any());
    }

    /** 响应丢失时集群内可能已有实例，必须保留台账供后续核对。 */
    @Test
    void uncertainCreateDoesNotHideInstance() {
        MiddlewareCreateRequest req = request("postgresql", "SINGLE");
        when(client.create(eq("postgresql"), any())).thenReturn(null);
        assertThatThrownBy(() -> service.create(req, "alice", "t1")).hasMessageContaining("确认");
        verify(instances).insert(ArgumentMatchers.argThat(row -> row.getDeletedAt() == null));
        verify(instances, never()).updateById(ArgumentMatchers.argThat(row -> row.getDeletedAt() != null));
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "UNKNOWN".equals(op.getStatus())));
    }

    /** R01-F08 在建桶后签发或读取地址失败时，仅回收本次新桶。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void bucketPreparationFailureReclaimsNewBucket(boolean failingCredential) {
        MiddlewareCreateRequest req = request("milvus", "STANDALONE");
        req.setObjectStorageType("PLATFORM");
        ObjectStorageBucketView bucket = new ObjectStorageBucketView();
        bucket.setId("bucket-id");
        bucket.setBucket("prepared-bucket");
        when(objectStorage.createBucket(any(), eq("alice"))).thenReturn(bucket);
        IllegalStateException failure = new IllegalStateException("prepare failed");
        if (failingCredential) {
            when(objectStorage.issueCredential(any(), eq("alice"))).thenThrow(failure);
        } else {
            when(objectStorage.issueCredential(any(), eq("alice")))
                    .thenReturn(new ObjectCredentialDTO("test-access", "test-secret"));
            when(objectStorage.s3Endpoint("c1")).thenThrow(failure);
        }
        assertThatThrownBy(() -> service.create(req, "alice", "t1")).isSameAs(failure);
        verify(objectStorage).createBucket(any(), eq("alice"));
        verify(objectStorage).deleteBucket(ArgumentMatchers.argThat(ref -> "bucket-id".equals(ref.getBucketId())),
                eq("alice"));
        verifyNoInteractions(operations, instances);
        verify(client, never()).create(any(), any());
    }

    /** R01-F10 仅请求安装 IK 时，确认执行面成功后再写入台账。 */
    @Test
    void onlyIkStillWritesTheFlag() {
        PlatformMiddlewareInstance row = existing("elasticsearch", "CLUSTER");
        MiddlewareScaleRequest req = new MiddlewareScaleRequest();
        req.setInstanceId("id");
        req.setIk(true);
        when(client.scale(eq("elasticsearch"), any())).thenReturn(true);
        service.scale(req, "alice", "t1");
        InOrder order = inOrder(client, instances, operations);
        order.verify(client).scale(eq("elasticsearch"), ArgumentMatchers.argThat(dto -> dto.getIk()));
        ArgumentCaptor<PlatformMiddlewareInstance> saved = ArgumentCaptor.forClass(PlatformMiddlewareInstance.class);
        order.verify(instances).updateById(saved.capture());
        order.verify(operations).updateById(any());
        assertThat(saved.getValue().getId()).isEqualTo(row.getId());
        assertThat(JsonMapper.builder().build().readTree(saved.getValue().getSpecJson()).get("ik").asBoolean()).isTrue();
    }

    /** 回写失败仅重试台账。重读时保留新出现的其他配置，不能回写旧状态。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void retriesOnlyTheLedgerAfterScale(boolean exception) {
        PlatformMiddlewareInstance original = existing("elasticsearch", "CLUSTER");
        original.setStatus("READY");
        original.setDisplayName("old name");
        original.setSpecJson("{\"ik\":false}");
        PlatformMiddlewareInstance current = existing("elasticsearch", "CLUSTER");
        current.setSpecJson("{\"ik\":false,\"retained\":123}");
        when(instances.selectAccessibleById("id", "t1")).thenReturn(original, current);
        when(client.scale(eq("elasticsearch"), any())).thenReturn(true);
        if (exception) {
            when(instances.updateById(any())).thenThrow(new IllegalStateException("write lost")).thenReturn(1);
        } else {
            when(instances.updateById(any())).thenReturn(0, 1);
        }
        MiddlewareScaleRequest request = new MiddlewareScaleRequest();
        request.setInstanceId("id");
        request.setIk(true);

        assertThat(service.scale(request, "alice", "t1")).isEqualTo(7L);

        ArgumentCaptor<PlatformMiddlewareInstance> writes = ArgumentCaptor.forClass(PlatformMiddlewareInstance.class);
        verify(instances, Mockito.times(2)).updateById(writes.capture());
        assertThat(writes.getValue().getSpecJson()).contains("\"ik\":true", "\"retained\":123");
        assertThat(writes.getAllValues()).allSatisfy(update -> {
            assertThat(update.getStatus()).isNull();
            assertThat(update.getDisplayName()).isNull();
            assertThat(update.getId()).isEqualTo("id");
        });
        verify(instances, never()).selectByPrimaryKey(any());
        verify(client).scale(eq("elasticsearch"), any());
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())
                && op.getMessage() == null));
    }

    /** 集群已确认执行，不能把台账的错误伪装成集群调用失败，也不能让用户以为全部已同步。 */
    @ParameterizedTest
    @ValueSource(strings = {"exception", "zero", "malformed", "lost-access"})
    @ExtendWith(OutputCaptureExtension.class)
    void unconfirmedFlagsReportSanitizedWarningWithoutRedispatch(String failure, CapturedOutput output) {
        PlatformMiddlewareInstance row = existing("elasticsearch", "CLUSTER");
        row.setSpecJson("malformed".equals(failure) ? "{private-spec" : "{\"ik\":false}");
        if ("lost-access".equals(failure)) {
            when(instances.selectAccessibleById("id", "t1")).thenReturn(row, null);
        }
        if ("exception".equals(failure)) {
            when(instances.updateById(any())).thenThrow(new IllegalStateException("private-sql"));
        } else {
            when(instances.updateById(any())).thenReturn(0);
        }
        when(client.scale(eq("elasticsearch"), any())).thenReturn(true);
        MiddlewareScaleRequest request = new MiddlewareScaleRequest();
        request.setInstanceId(row.getId());
        request.setIk(true);

        assertThatThrownBy(() -> service.scale(request, "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("台账")
                .hasMessageContaining("勿重复").hasMessageNotContaining("private-");
        verify(client).scale(eq("elasticsearch"), any());
        verify(instances, never()).selectByPrimaryKey(any());
        int expectedWrites = switch (failure) {
            case "malformed" -> 0;
            case "lost-access" -> 1;
            default -> 2;
        };
        verify(instances, Mockito.times(expectedWrites)).updateById(any());
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())
                && op.getMessage().contains("台账") && !op.getMessage().contains("private-")));
        assertThat(output.getAll()).contains("台账").doesNotContain("private-sql", "private-spec");
    }

    /** 台账与操作记录都不可写时，提示必须指出集群操作已确认，不能回显 SQL 或诱导重试。 */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    @ExtendWith(OutputCaptureExtension.class)
    void simultaneousLedgerAndOperationOutageStillReportsConfirmedScale(boolean exception, CapturedOutput output) {
        existing("elasticsearch", "CLUSTER");
        when(client.scale(eq("elasticsearch"), any())).thenReturn(true);
        when(instances.updateById(any())).thenThrow(new IllegalStateException("private-spec"));
        if (exception) {
            when(operations.updateById(any())).thenThrow(new IllegalStateException("private-operation"));
        } else {
            when(operations.updateById(any())).thenReturn(0);
        }
        MiddlewareScaleRequest req = new MiddlewareScaleRequest();
        req.setInstanceId("id");
        req.setIk(true);

        assertThatThrownBy(() -> service.scale(req, "alice", "t1"))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("台账")
                .hasMessageContaining("勿重复").hasMessageNotContaining("private-");
        verify(client).scale(eq("elasticsearch"), any());
        verify(operations).updateById(any());
        assertThat(output.getAll()).contains("台账", "操作记录").doesNotContain("private-spec", "private-operation");
    }

    /** 成功写入后响应丢失，已落库的关闭值 false 也能确认，不再重放。 */
    @Test
    void lostFlagReceiptIsConfirmedFromVisibleRow() {
        PlatformMiddlewareInstance original = existing("elasticsearch", "CLUSTER");
        original.setSpecJson("{\"kibana\":true}");
        PlatformMiddlewareInstance committed = existing("elasticsearch", "CLUSTER");
        committed.setSpecJson("{\"kibana\":false}");
        when(instances.selectAccessibleById("id", "t1")).thenReturn(original, committed);
        when(instances.updateById(any())).thenThrow(new IllegalStateException("commit receipt lost"));
        when(client.scale(eq("elasticsearch"), any())).thenReturn(true);
        MiddlewareScaleRequest req = new MiddlewareScaleRequest();
        req.setInstanceId("id");
        req.setKibana(false);

        assertThat(service.scale(req, "alice", "t1")).isEqualTo(7L);
        verify(instances, Mockito.times(2)).selectAccessibleById("id", "t1");
        verify(instances).updateById(any());
        verify(client).scale(eq("elasticsearch"), any());
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())
                && op.getMessage() == null));
    }

    /** 只有明确收到执行面的成功回执才显示 IK 已安装。 */
    @Test
    void unconfirmedScaleCannotMarkIkInstalled() {
        PlatformMiddlewareInstance row = existing("elasticsearch", "CLUSTER");
        MiddlewareScaleRequest req = new MiddlewareScaleRequest();
        req.setInstanceId(row.getId());
        req.setIk(true);
        when(client.scale(eq("elasticsearch"), any())).thenReturn(false);
        assertThatThrownBy(() -> service.scale(req, "alice", "t1")).hasMessageContaining("确认");
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "UNKNOWN".equals(op.getStatus())));
        verify(instances, never()).updateById(any());
    }

    /** 执行面未确认删除时，保持实例和数据可见。 */
    @Test
    void unconfirmedDeleteKeepsLedgerAndStorage() {
        PlatformMiddlewareInstance row = existing("milvus", "CLUSTER");
        MiddlewareDeleteRequest req = new MiddlewareDeleteRequest();
        req.setInstanceId("id");
        req.setKeepPvc(false);
        when(client.delete(eq("milvus"), any())).thenReturn(false);
        assertThatThrownBy(() -> service.delete(req, "alice", "t1")).hasMessageContaining("确认");
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "UNKNOWN".equals(op.getStatus())));
        verifyNoInteractions(expose, objectStorage);
        verify(instances, never()).updateById(any());
        assertThat(row.getDeletedAt()).isNull();
    }

    /** 附属清理未完成时，保留路由、桶和平台实例供核对及重试。 */
    @Test
    void incompleteCleanupIsVisibleAndKeepsStorage() {
        PlatformMiddlewareInstance row = existing("milvus", "CLUSTER");
        row.setSpecJson("{\"objectStorageBucketId\":\"bucket-id\"}");
        MiddlewareDeleteRequest req = new MiddlewareDeleteRequest();
        req.setInstanceId(row.getId());
        req.setKeepPvc(false);
        when(client.delete(eq("milvus"), any())).thenThrow(
                new CloudPlatformException(EnumResponseType.ERROR, "附属资源清理未完成"));

        assertThatThrownBy(() -> service.delete(req, "alice", "t1")).hasMessageContaining("清理未完成");
        verifyNoInteractions(expose, objectStorage);
        verify(instances, never()).updateById(any());
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "FAILED".equals(op.getStatus())
                && op.getMessage().contains("清理未完成")));
        assertThat(row.getDeletedAt()).isNull();
    }

    /** 实例删除成功后才清除暴露和台账，失败时继续保留可见数据。 */
    @Test
    void failedDeleteKeepsExposureAndLedger() {
        PlatformMiddlewareInstance row = existing("milvus", "CLUSTER");
        MiddlewareDeleteRequest req = new MiddlewareDeleteRequest();
        req.setInstanceId(row.getId());
        req.setKeepPvc(false);
        when(client.delete(eq("milvus"), any())).thenThrow(new IllegalStateException("delete failed"));
        assertThatThrownBy(() -> service.delete(req, "alice", "t1")).hasMessage("delete failed");
        verifyNoInteractions(expose, objectStorage);
        verify(instances, never()).updateById(any());
        assertThat(row.getDeletedAt()).isNull();
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "FAILED".equals(op.getStatus())));
    }

    /** 索引查询和删除都必须先校验实例，再按台账的租户和命名空间转发。 */
    @Test
    void indicesPreserveTenantAndDoNotTrimNames() {
        existing("elasticsearch", "CLUSTER");
        service.indices("id", "t1");
        service.index("id", " logs ", "t1");
        service.deleteIndex("id", " logs ", "t1");

        ArgumentCaptor<MiddlewareIndexRequestDTO> request = ArgumentCaptor.forClass(MiddlewareIndexRequestDTO.class);
        InOrder order = inOrder(instances, client);
        order.verify(instances).selectAccessibleById("id", "t1");
        order.verify(client).indices(eq("elasticsearch"), request.capture());
        order.verify(instances).selectAccessibleById("id", "t1");
        order.verify(client).index(eq("elasticsearch"), request.capture());
        order.verify(instances).selectAccessibleById("id", "t1");
        order.verify(client).deleteIndex(eq("elasticsearch"), request.capture());
        assertThat(request.getAllValues()).extracting(MiddlewareIndexRequestDTO::getIndex)
                .containsExactly(null, " logs ", " logs ");
        for (MiddlewareIndexRequestDTO dto : request.getAllValues()) {
            assertThat(dto.getTenantId()).isEqualTo("t1");
            assertThat(dto.getName()).isEqualTo("store");
            assertThat(dto.getNamespace()).isEqualTo("demo");
            assertThat(dto.getClusterId()).isEqualTo("c1");
            assertThat(dto.getInstanceId()).isEqualTo("id");
        }
    }

    /** 租户和产品错误优先于索引名错误，所有拒绝路径均不调用执行面。 */
    @Test
    void indexValidationPreservesOriginalErrorOrder() {
        PlatformMiddlewareInstance row = existing("mysql", "SINGLE");
        assertThatThrownBy(() -> service.index("id", "", "t1")).hasMessageContaining("只有 Elasticsearch");
        assertThatThrownBy(() -> service.indices("id", "t1")).hasMessageContaining("只有 Elasticsearch");
        assertThatThrownBy(() -> service.deleteIndex("id", null, "t1")).hasMessageContaining("只有 Elasticsearch");
        row.setCode("elasticsearch");
        assertThatThrownBy(() -> service.index("id", " ", "t1")).hasMessageContaining("缺少索引名");
        assertThatThrownBy(() -> service.deleteIndex("id", null, "t1")).hasMessageContaining("缺少索引名");
        row.setTenantId("other");
        assertThatThrownBy(() -> service.deleteIndex("id", null, "t1")).hasMessageContaining("无权操作该实例");
        verifyNoInteractions(client);
    }

    /** 标记按 IK、指标、Kibana 分三次回写。单项更新抛错时，剩余标记仍继续处理。 */
    @Test
    void scalePreservesEachFlagWriteAfterPartialFailure() {
        PlatformMiddlewareInstance row = existing("elasticsearch", "CLUSTER");
        row.setSpecJson("{\"unknown\":123}");
        when(components.flags("c1")).thenReturn(Map.of("servicemonitor", new ComponentFlagDTO(true, null, List.of())));
        MiddlewareScaleRequest req = new MiddlewareScaleRequest();
        req.setInstanceId(row.getId());
        req.setIk(true);
        req.setMetricsEnabled(true);
        req.setKibana(false);
        when(client.scale(eq("elasticsearch"), any())).thenReturn(true);
        List<String> attempts = new ArrayList<>();
        doAnswer(invocation -> {
            PlatformMiddlewareInstance patch = invocation.getArgument(0);
            assertThat(patch.getId()).isEqualTo(row.getId());
            attempts.add(patch.getSpecJson());
            if (attempts.size() == 2) {
                throw new IllegalStateException("write failed");
            }
            return 1;
        }).when(instances).updateById(any());

        assertThat(service.scale(req, "alice", "t1")).isEqualTo(7L);
        assertThat(attempts).containsExactly(
                "{\"unknown\":123,\"ik\":true}",
                "{\"unknown\":123,\"ik\":true,\"metricsEnabled\":true}",
                "{\"unknown\":123,\"ik\":true,\"metricsEnabled\":true,\"kibana\":false}");
        verify(operations).updateById(ArgumentMatchers.argThat(op -> "SUCCESS".equals(op.getStatus())));
    }

}
