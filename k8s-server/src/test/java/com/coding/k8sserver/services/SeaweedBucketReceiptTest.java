package com.coding.k8sserver.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.objectstorage.ObjectBucketRequestDTO;
import com.coding.common.models.objectstorage.ObjectBucketStatDTO;
import com.coding.common.models.system.ResponseData;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.components.ResourceAccessResolver;
import com.coding.k8sserver.components.SeaweedS3ConfigObjects;
import com.coding.k8sserver.configs.ObjectStorageProperties;
import com.coding.k8sserver.controllers.cluster.ObjectStorageController;
import io.fabric8.kubernetes.api.model.Secret;
import io.fabric8.kubernetes.api.model.SecretBuilder;
import io.fabric8.kubernetes.api.model.SecretList;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.api.model.apps.DeploymentBuilder;
import io.fabric8.kubernetes.api.model.apps.DeploymentList;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.NonNamespaceOperation;
import io.fabric8.kubernetes.client.dsl.Resource;
import io.fabric8.kubernetes.client.dsl.RollableScalableResource;
import io.minio.BucketExistsArgs;
import io.minio.ListObjectsArgs;
import io.minio.MakeBucketArgs;
import io.minio.MinioClient;
import io.minio.Result;
import io.minio.errors.ErrorResponseException;
import io.minio.messages.ErrorResponse;
import io.minio.messages.Item;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 通过真实执行面入口区分新建、复用和并发冲突，只有确认新建才允许调用方补偿。 */
class SeaweedBucketReceiptTest {
    private final ObjectBucketRequestDTO request = new ObjectBucketRequestDTO("c", "http://s3.invalid", "test-bucket");
    private final ResourceAccessResolver access = mock(ResourceAccessResolver.class);
    private final MinioClient s3 = mock(MinioClient.class);
    private final KubernetesClientFactory clients = mock(KubernetesClientFactory.class);
    private final ObjectStorageProperties properties = new ObjectStorageProperties();
    private final ObjectStorageController controller = new ObjectStorageController(
            new SeaweedS3Service(clients, properties), access);
    private MockedStatic<MinioClient> factory;

    @BeforeEach
    void configureStorage() {
        KubernetesClient k8s = mock(KubernetesClient.class, RETURNS_DEEP_STUBS);
        when(clients.getAdminClient("c")).thenReturn(k8s);
        NonNamespaceOperation<Deployment, DeploymentList, RollableScalableResource<Deployment>> deployments = mock();
        RollableScalableResource<Deployment> deployment = mock();
        when(k8s.apps().deployments().inNamespace(properties.getNamespace())).thenReturn(deployments);
        when(deployments.withName(properties.getS3Deployment())).thenReturn(deployment);
        when(deployment.get())
                .thenReturn(new DeploymentBuilder().withNewSpec().withNewTemplate().withNewSpec()
                        .addNewVolume().withNewSecret().withSecretName(properties.getConfigSecret()).endSecret()
                        .endVolume().endSpec().endTemplate().endSpec().build());
        String json = SeaweedS3ConfigObjects.adminOnly("fixture-access", "fixture-secret");
        String data = Base64.getEncoder().encodeToString(json.getBytes(StandardCharsets.UTF_8));
        NonNamespaceOperation<Secret, SecretList, Resource<Secret>> secrets = mock();
        Resource<Secret> configuration = mock();
        when(k8s.secrets().inNamespace(properties.getNamespace())).thenReturn(secrets);
        when(secrets.withName(properties.getConfigSecret())).thenReturn(configuration);
        when(configuration.get())
                .thenReturn(new SecretBuilder().addToData(SeaweedS3ConfigObjects.CONFIG_KEY, data).build());
        MinioClient.Builder builder = mock(MinioClient.Builder.class, RETURNS_SELF);
        when(builder.build()).thenReturn(s3);
        factory = mockStatic(MinioClient.class);
        factory.when(MinioClient::builder).thenReturn(builder);
    }

    @AfterEach
    void releaseFactory() {
        if (factory != null) {
            factory.close();
        }
    }

    @Test
    void existingBucketIsNotOwnedByThisRequest() throws Exception {
        when(s3.bucketExists(any(BucketExistsArgs.class))).thenReturn(true);
        ResponseData<Boolean> result = controller.createBucket(request);
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isEqualTo(false);
        verify(s3, never()).makeBucket(any(MakeBucketArgs.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"BucketAlreadyOwnedByYou", "BucketAlreadyExists"})
    void concurrentCreatorKeepsOwnership(String code) throws Exception {
        doThrow(rejection(code)).when(s3).makeBucket(any(MakeBucketArgs.class));
        ResponseData<Boolean> result = controller.createBucket(request);
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isEqualTo(false);
        verify(s3).makeBucket(any(MakeBucketArgs.class));
    }

    @Test
    void successfulCreationReturnsPositiveReceipt() throws Exception {
        ResponseData<Boolean> result = controller.createBucket(request);
        assertThat(result.getCode()).isEqualTo(200);
        assertThat(result.getData()).isEqualTo(true);
        verify(s3).makeBucket(any(MakeBucketArgs.class));
    }

    @Test
    @ExtendWith(OutputCaptureExtension.class)
    void unexpectedStorageFailureDoesNotExposeProviderDetails(CapturedOutput output) throws Exception {
        doThrow(rejection("AccessDenied")).when(s3).makeBucket(any(MakeBucketArgs.class));
        assertThatThrownBy(() -> controller.createBucket(request)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("拒绝").hasMessageNotContaining("private-provider");
        assertThat(output.getAll()).doesNotContain("private-provider");
    }

    @Test
    void deniedClusterNeverReachesStorage() {
        CloudPlatformException denied = new CloudPlatformException(10043, "无权操作");
        doThrow(denied).when(access).assertClusterAccess("c");
        assertThatThrownBy(() -> controller.createBucket(request)).isSameAs(denied);
        verifyNoInteractions(clients, s3);
    }

    private static ErrorResponseException rejection(String code) {
        ErrorResponse reason = mock(ErrorResponse.class);
        when(reason.code()).thenReturn(code);
        when(reason.message()).thenReturn("private-provider");
        ErrorResponseException failure = mock(ErrorResponseException.class);
        when(failure.errorResponse()).thenReturn(reason);
        return failure;
    }

    /** 达到计数上限仍需检查是否有下一项，刚好达到上限的桶不标记为截断。 */
    @Test
    void bucketStatsDistinguishExactLimitAndOverflow() {
        Item item = mock(Item.class);
        when(item.size()).thenReturn(2L);
        Result<Item> entry = new Result<>(item);
        int limit = SeaweedS3Service.STATS_MAX_OBJECTS;
        when(s3.listObjects(any(ListObjectsArgs.class)))
                .thenReturn(Collections.nCopies(limit, entry))
                .thenReturn(Collections.nCopies(limit + 1, entry));
        SeaweedS3Service storage = new SeaweedS3Service(clients, properties);

        assertThat(storage.bucketStats("c", "http://s3.invalid", List.of("first", "second")))
                .containsExactly(new ObjectBucketStatDTO("first", 2L * limit, limit, false),
                        new ObjectBucketStatDTO("second", 2L * limit, limit, true));
    }
}
