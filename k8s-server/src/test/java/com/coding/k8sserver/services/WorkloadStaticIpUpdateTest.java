package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.PodTemplateDTO;
import com.coding.common.models.k8s.dto.WorkloadDTO;
import com.coding.k8score.converter.impl.workload.WorkloadConverter;
import com.coding.k8score.operations.workload.WorkloadOperations;
import com.coding.k8sserver.KubernetesApiFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static com.coding.k8score.converter.impl.workload.WorkloadConverter.ANNOTATION_IP_ADDRS;
import static org.assertj.core.api.Assertions.assertThat;

/** 用本机 Kubernetes 接口核对完整编辑发出的 SSA 请求体，避免用模拟响应代替实际写入内容。 */
class WorkloadStaticIpUpdateTest {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String UNREADABLE = "[\"10.0.0.7\"";
    private static final String DUAL = "[\"10.0.0.7\",\"fd00::7\"]";
    private KubernetesApiFixture api;
    private WorkloadOperations operations;

    @BeforeEach
    void open() throws IOException {
        api = new KubernetesApiFixture();
        operations = new WorkloadOperations(api.client, new WorkloadConverter());
    }

    @AfterEach
    void close() {
        api.close();
    }

    /** 普通表单改镜像时原注解应随请求原样回写，不能误当作用户主动清空。 */
    @ParameterizedTest
    @ValueSource(strings = {"Deployment", "StatefulSet", "DaemonSet"})
    void keepsUnparsedAnnotationOnUnrelatedEdit(String kind) {
        WorkloadDTO edit = read(kind, UNREADABLE);
        assertThat(edit.getPodTemplate().getStaticIps()).isNull();
        assertThat(edit.getPodTemplate().getAnnotations()).containsEntry(ANNOTATION_IP_ADDRS, UNREADABLE);
        edit.getPodTemplate().getSpec().getContainers().getFirst().setImage("web:v2");
        operations.update(edit);

        JsonNode patch = patch(kind);
        assertThat(patch.at("/spec/template/spec/containers/0/image").asString()).isEqualTo("web:v2");
        assertThat(patch.at("/spec/template/metadata/annotations/other").asString()).isEqualTo("keep");
        assertThat(patch.at("/spec/template/metadata/annotations").path(ANNOTATION_IP_ADDRS).asString())
                .isEqualTo(UNREADABLE);
    }

    /** 即使模板没有其他注解，无法解析的原值也不能随空集合被清掉。 */
    @ParameterizedTest
    @ValueSource(strings = {"  ", "not-json", "{\"ip\":\"10.0.0.7\"}"})
    void preservesOnlyOriginalUnreadableValue(String raw) {
        WorkloadDTO edit = read("Deployment", raw);
        edit.getPodTemplate().setAnnotations(Map.of(ANNOTATION_IP_ADDRS, raw));
        operations.update(edit);
        assertThat(annotations().path(ANNOTATION_IP_ADDRS).asString()).isEqualTo(raw);
    }

    /** 可识别的双栈地址由专用字段管理，允许修改或显式清空，其他注解始终保留。 */
    @ParameterizedTest
    @ValueSource(strings = {"Deployment", "StatefulSet"})
    void validAddressesStillUseTheDedicatedField(String kind) {
        WorkloadDTO edit = read(kind, DUAL);
        PodTemplateDTO template = edit.getPodTemplate();
        assertThat(template.getStaticIps()).containsExactly("10.0.0.7", "fd00::7");
        assertThat(template.getAnnotations()).containsOnlyKeys("other");
        operations.update(edit);
        assertThat(patch(kind).at("/spec/template/metadata/annotations").path(ANNOTATION_IP_ADDRS).asString())
                .isEqualTo(DUAL);

        template.setStaticIps(null);
        operations.update(edit);
        JsonNode cleared = patch(kind).at("/spec/template/metadata/annotations");
        assertThat(cleared.has(ANNOTATION_IP_ADDRS)).isFalse();
        assertThat(cleared.path("other").asString()).isEqualTo("keep");
    }

    @Test
    void explicitReplacementAndRemovalTakePrecedenceOverUnreadableAnnotation() {
        WorkloadDTO edit = read("Deployment", UNREADABLE);
        edit.getPodTemplate().setStaticIps(List.of("10.0.0.8"));
        operations.update(edit);
        assertThat(annotations().path(ANNOTATION_IP_ADDRS).asString()).isEqualTo("[\"10.0.0.8\"]");

        edit.getPodTemplate().setStaticIps(List.of());
        operations.update(edit);
        assertThat(annotations().has(ANNOTATION_IP_ADDRS)).isFalse();

        edit.getPodTemplate().setStaticIps(null);
        edit.getPodTemplate().setAnnotations(Map.of("other", "keep"));
        operations.update(edit);
        assertThat(annotations().has(ANNOTATION_IP_ADDRS)).isFalse();
    }

    /** 不能通过通用注解新增、修改固定 IP 或绕过专用字段的清空语义。 */
    @ParameterizedTest
    @ValueSource(strings = {DUAL, "forged"})
    void rawInputIsNotANewSourceOfAddresses(String raw) {
        WorkloadDTO edit = read("Deployment", UNREADABLE);
        edit.getPodTemplate().setAnnotations(Map.of(ANNOTATION_IP_ADDRS, raw));
        operations.update(edit);
        assertThat(annotations().has(ANNOTATION_IP_ADDRS)).isFalse();

        api.absent(path("Deployment"));
        operations.create(edit);
        assertThat(annotations().has(ANNOTATION_IP_ADDRS)).isFalse();
    }

    @Test
    void changedLiveAnnotationCannotBeRestoredFromStaleForm() {
        WorkloadDTO edit = read("Deployment", UNREADABLE);
        read("Deployment", "different");
        operations.update(edit);
        assertThat(annotations().has(ANNOTATION_IP_ADDRS)).isFalse();
    }

    /** 即使普通注解与线上合法值一致，专用字段明确清空后也不能再从注解恢复地址。 */
    @Test
    void rawCopyOfValidAddressesCannotUndoAnExplicitClear() {
        WorkloadDTO edit = read("Deployment", DUAL);
        edit.getPodTemplate().setStaticIps(null);
        edit.getPodTemplate().setAnnotations(Map.of(ANNOTATION_IP_ADDRS, DUAL));
        operations.update(edit);
        assertThat(annotations().has(ANNOTATION_IP_ADDRS)).isFalse();
    }

    /** 模拟从详情读取后经 JSON 表单提交，保留注解并区分普通容器与初始化容器。 */
    private WorkloadDTO read(String kind, String raw) {
        Map<String, Object> template = Map.of(
                "metadata", Map.of("labels", Map.of("app", "web"),
                        "annotations", Map.of(ANNOTATION_IP_ADDRS, raw, "other", "keep")),
                "spec", Map.of("containers", List.of(Map.of("name", "web", "image", "web:v1")),
                        "initContainers", List.of(Map.of("name", "init", "image", "setup:v1"))));
        Map<String, Object> live = Map.of("kind", kind, "apiVersion", "apps/v1",
                "metadata", Map.of("name", "web", "namespace", "team", "uid", "workload-uid",
                        "annotations", Map.of("description", "description")),
                "spec", Map.of("template", template, "selector", Map.of("matchLabels", Map.of("app", "web"))));
        api.get(path(kind), live);
        api.write("PATCH", path(kind), 200, live);
        WorkloadDTO dto = operations.get("team", "web");
        assertThat(dto.getUid()).isEqualTo("workload-uid");
        assertThat(dto.getDescription()).isEqualTo("description");
        assertThat(dto.getKind()).isEqualTo(kind.toLowerCase(Locale.ROOT));
        assertThat(dto.getImages()).containsExactly("web:v1");
        assertThat(dto.getPodTemplate().getLabels()).containsEntry("app", "web");
        return JSON.readValue(JSON.writeValueAsBytes(dto), WorkloadDTO.class);
    }

    private JsonNode annotations() {
        return patch("Deployment").at("/spec/template/metadata/annotations");
    }

    private JsonNode patch(String kind) {
        return JSON.readTree(api.written("PATCH", path(kind)));
    }

    private static String path(String kind) {
        return "/apis/apps/v1/namespaces/team/" + kind.toLowerCase(Locale.ROOT) + "s/web";
    }
}
