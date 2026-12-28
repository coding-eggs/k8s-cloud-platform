package com.coding.k8score.converter.impl.workload;

import com.coding.common.config.JsonMapperConfig;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import io.fabric8.kubernetes.api.model.PodTemplateSpec;
import io.fabric8.kubernetes.api.model.ProjectedVolumeSource;
import io.fabric8.kubernetes.api.model.apps.Deployment;
import io.fabric8.kubernetes.client.utils.Serialization;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 通过工作负载的读写入口验证投影卷，包含已有模板中的令牌，不改变业务准入规则。 */
class WorkloadConverterProjectedTest {

    private static final JsonMapper JSON = new JsonMapperConfig().jsonMapper();
    private final WorkloadConverter converter = new WorkloadConverter();

    @ParameterizedTest
    @ValueSource(strings = {"deployment", "statefulset", "daemonset"})
    void sixSourcesKeepOrderExplicitValuesAndResourceUnits(String kind) {
        String projected = """
                {"defaultMode":420,"sources":[
                  {"configMap":{"name":"cfg","optional":false,"items":[
                    {"key":"b","path":"conf/b","mode":0},{"key":"a","path":"conf/a"}]}},
                  {"secret":{"name":"files","optional":true,"items":[{"key":"ca","path":"tls/ca","mode":511}]}},
                  {"downwardAPI":{"items":[
                    {"path":"labels","mode":0,"fieldRef":{"apiVersion":"v1","fieldPath":"metadata.labels"}},
                    {"path":"cpu","resourceFieldRef":{"containerName":"main","resource":"limits.cpu","divisor":"1m"}}]}},
                  {"clusterTrustBundle":{"signerName":"test.example/ca","path":"roots","optional":false,
                    "labelSelector":{"matchLabels":{"env":"prod"},
                      "matchExpressions":[{"key":"zone","operator":"In","values":["east","west"]}]}}},
                  {"podCertificate":{"signerName":"test.example/ca","keyType":"ED25519","maxExpirationSeconds":3600,
                    "credentialBundlePath":"bundle","keyPath":"key","certificateChainPath":"chain",
                    "userAnnotations":{"test.example/usage":"demo"}}},
                  {"serviceAccountToken":{"path":"identity","audience":"demo","expirationSeconds":3600}}
                ]}
                """;

        // 1 毫核经平台基础单位往返后写成 0.001，其他字段和数组顺序应完全一致。
        JsonNode expected = JSON.readTree(projected.replace("\"1m\"", "\"0.001\""));
        assertThat(roundTrip(kind, projected)).isEqualTo(expected);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deployment", "statefulset", "daemonset"})
    void signerWithExplicitEmptySelectorStaysDistinctFromOmittedSelector(String kind) {
        String projected = """
                {"defaultMode":0,"sources":[
                  {"clusterTrustBundle":{"signerName":"test.example/ca","labelSelector":{},"path":"all"}},
                  {"clusterTrustBundle":{"signerName":"test.example/ca","path":"none","optional":true}},
                  {"clusterTrustBundle":{"name":"by-name","path":"named"}}
                ]}
                """;

        // 同一个卷并列三种选择方式，不能把显式空对象删掉，也不能给省略的选择器补对象。
        assertThat(roundTrip(kind, projected)).isEqualTo(JSON.readTree(projected));
    }

    @ParameterizedTest
    @ValueSource(strings = {"deployment", "statefulset", "daemonset"})
    void omittedFieldsStayAbsentAndSingleCertificateOutputIsPreserved(String kind) {
        String projected = """
                {"sources":[
                  {"configMap":{"name":"settings"}},{"downwardAPI":{}},{"secret":{"name":"files"}},
                  {"podCertificate":{"signerName":"test.example/ca","keyType":"RSA3072","keyPath":"key"}},
                  {"serviceAccountToken":{"path":"token"}}
                ]}
                """;

        assertThat(roundTrip(kind, projected)).isEqualTo(JSON.readTree(projected));
    }

    /** 使用真实 Fabric8 清单和平台 JSON 映射器模拟读取、回填和整模板写回。 */
    private JsonNode roundTrip(String kind, String projected) {
        Deployment input = Serialization.unmarshal("""
                {"apiVersion":"apps/v1","kind":"Deployment","metadata":{"name":"demo","namespace":"test"},
                 "spec":{"selector":{"matchLabels":{"app":"demo"}},"template":{"metadata":{"labels":{"app":"demo"}},
                   "spec":{"containers":[{"name":"main","image":"example:v1"}],
                           "volumes":[{"name":"bundle","projected":%s}]}}}}
                """.formatted(projected), Deployment.class);
        // 用同一份读回的模板覆盖三个写入入口，JSON 往返还能暴露空选择器被序列化掉的问题。
        WorkloadDTO detail = converter.revert(input);
        WorkloadDTO request = JSON.readValue(JSON.writeValueAsString(detail), WorkloadDTO.class);
        request.setKind(kind);
        PodTemplateSpec template = switch (kind) {
            case "deployment" -> converter.convertDeployment(request).getSpec().getTemplate();
            case "statefulset" -> converter.convertStatefulSet(request).getSpec().getTemplate();
            case "daemonset" -> converter.convertDaemonSet(request).getSpec().getTemplate();
            default -> throw new AssertionError(kind);
        };
        assertThat(template.getSpec().getVolumes()).hasSize(1);
        ProjectedVolumeSource result = template.getSpec().getVolumes().getFirst().getProjected();
        // 检查实际写给 Kubernetes 的字段，避免只比较 Java 对象时忽略 null 和 {} 的差异。
        return JSON.readTree(Serialization.asJson(result));
    }
}
