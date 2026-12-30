package com.coding.platformapi.services.validation;

import com.coding.common.config.JsonMapperConfig;
import com.coding.common.exception.CloudPlatformException;
import com.coding.common.models.k8s.dto.VolumeDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.common.security.RestrictedResourceAccess;
import com.coding.platformapi.app.AppScheduling;
import com.coding.platformapi.app.AppServiceDesired;
import com.coding.platformapi.app.AppSnapshot;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.k8s.K8sComponentClient;
import com.coding.platformapi.services.WorkloadGpuService;
import com.coding.platformapi.services.WorkloadService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/** 用同一批输入检查工作负载 DTO、应用草稿和已保存快照的投影卷边界。 */
class ProjectedVolumeValidatorTest {

    private static final JsonMapper JSON = new JsonMapperConfig().jsonMapper();
    private final WorkloadValidator validator = new WorkloadValidator(mock(RestrictedResourceAccess.class));

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            投影来源 | {}
            投影来源 | {"sources":[]}
            sources | {"sources":[null]}
            sources | {"sources":[{}]}
            sources | {"sources":[{"configMap":{"name":"cfg"},"secret":{"name":"files"}}]}
            name    | {"sources":[{"configMap":{}}]}
            name    | {"sources":[{"secret":{"name":" "}}]}
            items   | {"sources":[{"configMap":{"name":"cfg","items":[null]}}]}
            items   | {"sources":[{"secret":{"name":"files","items":[null]}}]}
            items   | {"sources":[{"downwardAPI":{"items":[null]}}]}
            key     | {"sources":[{"configMap":{"name":"cfg","items":[{"path":"a"}]}}]}
            path    | {"sources":[{"secret":{"name":"files","items":[{"key":"a"}]}}]}
            fieldRef | {"sources":[{"downwardAPI":{"items":[{"path":"a"}]}}]}
            fieldRef | {"sources":[{"downwardAPI":{"items":[{"path":"a","fieldRef":{},"resourceFieldRef":{}}]}}]}
            path    | {"sources":[{"serviceAccountToken":{}}]}
            signerName | {"sources":[{"clusterTrustBundle":{"path":"ca"}}]}
            signerName | {"sources":[{"clusterTrustBundle":{"name":"ca","signerName":"test.example/ca","path":"a"}}]}
            labelSelector | {"sources":[{"clusterTrustBundle":{"name":"ca","labelSelector":{},"path":"a"}}]}
            matchExpressions | {"sources":[{"clusterTrustBundle":{"signerName":"test.example/ca","path":"a","labelSelector":{"matchExpressions":[null]}}}]}
            matchExpressions | {"sources":[{"clusterTrustBundle":{"signerName":"test.example/ca","path":"a","labelSelector":{"matchExpressions":[{}]}}}]}
            matchLabels | {"sources":[{"clusterTrustBundle":{"signerName":"test.example/ca","path":"a","labelSelector":{"matchLabels":{"env":null}}}}]}
            path    | {"sources":[{"clusterTrustBundle":{"name":"ca"}}]}
            signerName | {"sources":[{"podCertificate":{"keyType":"ED25519","keyPath":"k"}}]}
            keyType | {"sources":[{"podCertificate":{"signerName":"test.example/ca","keyPath":"k"}}]}
            keyType | {"sources":[{"podCertificate":{"signerName":"test.example/ca","keyType":"bad","keyPath":"k"}}]}
            keyPath | {"sources":[{"podCertificate":{"signerName":"test.example/ca","keyType":"ED25519"}}]}
            defaultMode | {"defaultMode":-1,"sources":[{"secret":{"name":"files"}}]}
            defaultMode | {"defaultMode":644,"sources":[{"secret":{"name":"files"}}]}
            mode | {"sources":[{"configMap":{"name":"cfg","items":[{"key":"a","path":"a","mode":512}]}}]}
            mode | {"sources":[{"secret":{"name":"files","items":[{"key":"a","path":"a","mode":-1}]}}]}
            mode | {"sources":[{"downwardAPI":{"items":[{"path":"a","fieldRef":{"fieldPath":"metadata.name"},"mode":644}]}}]}
            """)
    void invalidVolumeIsRejectedBeforeConversionOrSnapshotCleanup(String field, String projected) {
        WorkloadDTO body = workload(projected);
        Map<String, Object> volume = volume(projected);
        // 旧快照可绕过草稿保存，发布时也必须在清理 null 元素前拒绝非法内容。
        assertAll(
                () -> assertThatThrownBy(() -> validator.validate(body)).isInstanceOf(CloudPlatformException.class)
                        .hasMessageContaining("bundle").hasMessageContaining(field),
                () -> assertThatThrownBy(() -> AppServiceDesired.normalize(desired(volume)))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("bundle").hasMessageContaining(field),
                () -> assertThatThrownBy(() -> AppScheduling.k8sVolumes(List.of(volume)))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("bundle").hasMessageContaining(field));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"configMap\":{\"name\":\"cfg\",\"items\":[{\"key\":\"b\",\"path\":\"same\"}]}}",
            "{\"secret\":{\"name\":\"files\",\"items\":[{\"key\":\"b\",\"path\":\"same\"}]}}",
            "{\"downwardAPI\":{\"items\":[{\"path\":\"same\",\"fieldRef\":{\"fieldPath\":\"metadata.name\"}}]}}",
            "{\"clusterTrustBundle\":{\"name\":\"ca\",\"path\":\"same\"}}",
            "{\"serviceAccountToken\":{\"path\":\"same\"}}",
            "{\"podCertificate\":{\"signerName\":\"test.example/ca\",\"keyType\":\"ED25519\",\"keyPath\":\"same\"}}"
    })
    void allSixSourcesShareOneOutputDirectory(String other) {
        String projected = """
                {"sources":[{"configMap":{"name":"cfg","items":[{"key":"a","path":"same"}]}},%s]}
                """.formatted(other);
        WorkloadDTO body = workload(projected);
        Map<String, Object> draft = desired(volume(projected));
        assertAll(
                () -> assertThatThrownBy(() -> validator.validate(body)).hasMessageContaining("重复"),
                () -> assertThatThrownBy(() -> AppServiceDesired.normalize(draft)).hasMessageContaining("重复"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"/abs", "../a", "dir/../a", "..data", " "})
    void outputMustStayInsideTheVolume(String path) {
        String projected = """
                {"sources":[{"clusterTrustBundle":{"name":"ca","path":"%s"}}]}
                """.formatted(path);
        assertThatThrownBy(() -> validator.validate(workload(projected)))
                .isInstanceOf(CloudPlatformException.class).hasMessageContaining("path");
    }

    @Test
    void projectedReaderStopsAtTheEndOfItsFieldAndLeavesOuterJsonChecksIntact() {
        String json = """
                {"projected":{"sources":[{"secret":{"name":"ref"}}]},"name":"bundle","type":"projected"}
                """;
        // 只读取 projected 子对象，后面的卷名称要交给外层映射器，最外层多余 JSON 仍应报错。
        VolumeDTO parsed = JSON.readValue(json, VolumeDTO.class);
        assertThat(parsed.getName()).isEqualTo("bundle");
        assertThat(parsed.getType()).isEqualTo("projected");
        assertThatThrownBy(() -> JSON.readValue(json + "{}", VolumeDTO.class)).isInstanceOf(JacksonException.class);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"downwardAPI\":{\"items\":[{\"path\":\"a\",\"fieldRef\":{}}]}}",
            "{\"downwardAPI\":{\"items\":[{\"path\":\"a\",\"resourceFieldRef\":{}}]}}"})
    void missingDownwardFieldIsRejectedBeforeConversion(String source) {
        WorkloadDTO body = workload("{\"sources\":[" + source + "]}");
        assertThatThrownBy(() -> validator.validate(body)).isInstanceOf(CloudPlatformException.class)
                .hasMessageContaining("downwardAPI").hasMessageContaining("items");
    }

    @ParameterizedTest
    @ValueSource(strings = {"dir/./a", "dir//a", "./dir/a", "dir/a/"})
    void pathAliasesMustNotOverwriteTheSameFile(String path) {
        String projected = """
                {"sources":[{"secret":{"name":"files","items":[{"key":"a","path":"dir/a"}]}},
                  {"clusterTrustBundle":{"name":"roots","path":"%s"}}]}
                """.formatted(path);
        assertAll(
                () -> assertThatThrownBy(() -> validator.validate(workload(projected))).hasMessageContaining("重复"),
                () -> assertThatThrownBy(() -> AppScheduling.k8sVolumes(List.of(volume(projected))))
                        .hasMessageContaining("重复"));
    }

    @ParameterizedTest
    @CsvSource({"tls,tls/keys/key", "tls/keys/key,./tls", "tls/key,tls//key/chain"})
    void fileCannotAlsoBeAnOutputDirectoryInEitherOrder(String first, String second) {
        String projected = """
                {"sources":[{"secret":{"name":"files","items":[{"key":"a","path":"%s"}]}},
                  {"podCertificate":{"signerName":"test.example/ca","keyType":"ED25519","keyPath":"%s"}}]}
                """.formatted(first, second);
        // 两个不同的相对路径仍可能占用同一个文件和目录，顺序不影响结果。
        assertAll(
                () -> assertThatThrownBy(() -> validator.validate(workload(projected))).hasMessageContaining("目录"),
                () -> assertThatThrownBy(() -> AppServiceDesired.normalize(desired(volume(projected))))
                        .hasMessageContaining("目录"),
                () -> assertThatThrownBy(() -> AppScheduling.k8sVolumes(List.of(volume(projected))))
                        .hasMessageContaining("目录"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"key\":\"env\",\"operator\":\"In\",\"values\":[]}",
            "{\"key\":\"env\",\"operator\":\"NotIn\",\"values\":[null]}",
            "{\"key\":\"env\",\"operator\":\"Exists\",\"values\":[\"prod\"]}",
            "{\"key\":\"env\",\"operator\":\"Gt\",\"values\":[\"2\"]}"})
    void malformedSelectorExpressionsMustNotSurviveOrLoseValuesDuringCleanup(String expression) {
        String projected = """
                {"sources":[{"clusterTrustBundle":{"signerName":"test.example/ca","path":"roots",
                  "labelSelector":{"matchExpressions":[%s]}}}]}
                """.formatted(expression);
        assertAll(
                () -> assertThatThrownBy(() -> validator.validate(workload(projected))).hasMessageContaining("matchExpressions"),
                () -> assertThatThrownBy(() -> AppScheduling.k8sVolumes(List.of(volume(projected))))
                        .hasMessageContaining("matchExpressions"));
    }

    @Test
    void unknownConditionMustNotBecomeAMatchAllSelectorAtBindingOrRelease() {
        String projected = """
                {"sources":[{"clusterTrustBundle":{"signerName":"test.example/ca","path":"ca",
                  "labelSelector":{"matchLabel":{"env":"prod"}}}}]}
                """;
        // 拼错的筛选字段被默认 DTO 绑定忽略后会留下 {}，意外扩大到整个签名者。
        assertAll(
                () -> assertThatThrownBy(() -> workload(projected)).isInstanceOf(JacksonException.class),
                () -> assertThatThrownBy(() -> AppScheduling.k8sVolumes(List.of(volume(projected))))
                        .isInstanceOf(CloudPlatformException.class).hasMessageContaining("labelSelector"));
    }

    @Test
    void permissionBindingKeepsOtherNumericFieldsExactAndDoesNotInspectAnnotationKeys() {
        WorkloadDTO body = workload("""
                {"sources":[{"downwardAPI":{"items":[{"path":"cpu","resourceFieldRef":{
                  "resource":"limits.cpu","containerName":"main","divisor":0.1234567890123456789012300}}]}},
                  {"podCertificate":{"signerName":"test.example/ca","keyType":"ED25519","keyPath":"key",
                    "userAnnotations":{"test.example/mode":"keep"}}}]}
                """);
        VolumeDTO volume = body.getPodTemplate().getSpec().getVolumes().getFirst();
        BigDecimal divisor = volume.getProjected().getSources().getFirst().getDownwardAPI()
                .getItems().getFirst().getResourceFieldRef().getDivisor();
        assertThat(divisor).isEqualTo(new BigDecimal("0.1234567890123456789012300"));
        assertThat(volume.getProjected().getSources().getLast().getPodCertificate().getUserAnnotations())
                .containsEntry("test.example/mode", "keep");
    }

    @Test
    void missingProjectionAndNonObjectAppEntriesAreRejectedInsteadOfDisappearing() {
        WorkloadDTO body = workload("null");
        assertThatThrownBy(() -> validator.validate(body)).hasMessageContaining("投影来源");
        Map<String, Object> missing = Map.of("name", "bundle", "type", "projected");
        assertThatThrownBy(() -> AppScheduling.k8sVolumes(List.of(missing))).hasMessageContaining("投影来源");
        for (String source : List.of("false", "{\"secret\":42}", "{\"other\":{}}",
                "{\"configMap\":{\"name\":\"cfg\",\"items\":{}}}")) {
            Map<String, Object> invalid = volume("{\"sources\":[" + source + "]}");
            assertThatThrownBy(() -> AppServiceDesired.normalize(desired(invalid)))
                    .isInstanceOf(CloudPlatformException.class).hasMessageContaining("sources");
        }
    }

    @Test
    void twoCertificateOutputsCannotWriteTheSameFile() {
        WorkloadDTO body = workload("""
                {"sources":[{"podCertificate":{"signerName":"test.example/ca","keyType":"ED25519",
                  "keyPath":"k","credentialBundlePath":"k"}}]}
                """);
        assertThatThrownBy(() -> validator.validate(body)).hasMessageContaining("重复");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.5", "4294967296", "\"420\""})
    void invalidModeCannotBeSilentlyTruncatedConvertedOrDiscarded(String value) {
        for (String projected : List.of(
                "{\"defaultMode\":" + value + ",\"sources\":[{\"secret\":{\"name\":\"files\"}}]}",
                """
                {"sources":[{"configMap":{"name":"cfg","items":[{"key":"k","path":"p","mode":%s}]}}]}
                """.formatted(value),
                """
                {"sources":[{"downwardAPI":{"items":[{"path":"p","fieldRef":{"fieldPath":"metadata.name"},"mode":%s}]}}]}
                """.formatted(value))) {
            // DTO 已是 Integer，必须在绑定时阻止截断。应用草稿仍是原始 JSON 结构。
            assertAll(
                    () -> assertThatThrownBy(() -> workload(projected)).isInstanceOf(JacksonException.class),
                    () -> assertThatThrownBy(() -> AppServiceDesired.normalize(desired(volume(projected))))
                            .isInstanceOf(CloudPlatformException.class).hasMessageContaining("bundle"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "420", "511", "null"})
    void acceptsAllSourcesDistinctCertificateFilesAndIndependentVolumes(String mode) {
        String projected = """
                {"defaultMode":%1$s,"sources":[
                  {"serviceAccountToken":{"path":"token"}},
                  {"configMap":{"name":"cfg","optional":false,"items":[{"key":"k","path":"a","mode":%1$s}]}},
                  {"configMap":{"name":"other"}},{"secret":{"name":"files","items":[]}},
                  {"downwardAPI":{}},{"configMap":{"name":"cfg","items":[
                    {"key":"first","path":"tls/key"},{"key":"second","path":"tls/key-backup"}]}},
                  {"downwardAPI":{"items":[{"path":"b","mode":%1$s,"fieldRef":{"fieldPath":"metadata.labels"}},
                    {"path":"c","resourceFieldRef":{"resource":"limits.cpu","containerName":"main","divisor":0.001}}]}},
                  {"clusterTrustBundle":{"name":"ca","path":"roots"}},
                  {"clusterTrustBundle":{"signerName":"test.example/ca","path":"all","labelSelector":{}}},
                  {"clusterTrustBundle":{"signerName":"test.example/ca","path":"subset",
                    "labelSelector":{"matchLabels":{"visible":""},"matchExpressions":[
                      {"key":"prod","operator":"Exists"},{"key":"env","operator":"NotIn","values":["dev"]}]}}},
                  {"podCertificate":{"signerName":"test.example/ca","keyType":"RSA3072","certificateChainPath":"chain"}},
                  {"podCertificate":{"signerName":"test.example/ca","keyType":"ED25519","keyPath":"key","credentialBundlePath":"bundle"}}
                ]}
                """.formatted(mode);
        WorkloadDTO body = workload(projected);
        // 相同文件名在不同卷中互不冲突，未指定 items 的来源也不推测键名。
        WorkloadDTO another = workload(projected);
        another.getPodTemplate().getSpec().getVolumes().getFirst().setName("another");
        body.getPodTemplate().getSpec().getVolumes().addAll(another.getPodTemplate().getSpec().getVolumes());
        assertThatCode(() -> validator.validate(body)).doesNotThrowAnyException();

        Map<String, Object> original = volume(projected);
        Map<String, Object> normalized = AppServiceDesired.normalize(desired(original));
        assertThat(AppServiceDesired.normalize(normalized)).isEqualTo(normalized);
        assertThat(AppScheduling.k8sVolumes(List.of(original))).hasSize(1);
    }

    @Test
    void rejectsBrokenSourceBeforeCreateUpdateOrGpuPreview() {
        K8sClient client = mock(K8sClient.class);
        K8sComponentClient components = mock(K8sComponentClient.class);
        WorkloadService service = new WorkloadService(client, null, validator, null, null, null);
        WorkloadDTO body = workload("{\"sources\":[null]}");

        assertAll(
                () -> assertThatThrownBy(() -> service.create(body)).isInstanceOf(CloudPlatformException.class),
                () -> assertThatThrownBy(() -> service.update(body)).isInstanceOf(CloudPlatformException.class),
                () -> assertThatThrownBy(() -> new WorkloadGpuService(components).preview(body))
                        .isInstanceOf(CloudPlatformException.class),
                () -> verifyNoInteractions(client, components));
    }

    private static WorkloadDTO workload(String projected) {
        return JSON.readValue("""
                {"kind":"deployment","name":"demo","namespace":"test","podTemplate":{"spec":{
                  "containers":[{"name":"main","image":"example:v1"}],
                  "volumes":[{"name":"bundle","type":"projected","projected":%s}]}}}
                """.formatted(projected), WorkloadDTO.class);
    }

    private static Map<String, Object> volume(String projected) {
        return Map.of("name", "bundle", "type", "projected", "projected", AppSnapshot.parseMap(projected));
    }

    private static Map<String, Object> desired(Map<String, Object> volume) {
        return Map.of("imageRepo", "example/api", "imageTag", "1", "port", 8080, "volumes", List.of(volume));
    }
}
