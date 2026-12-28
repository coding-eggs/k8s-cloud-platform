package com.coding.k8score.operations.core;

import com.coding.common.config.JsonMapperConfig;
import com.coding.common.models.k8s.dto.NodeAddressDTO;
import com.coding.common.models.k8s.dto.NodeDTO;
import com.coding.k8score.converter.impl.core.CoreV1NodeConverter;
import io.fabric8.kubernetes.api.model.Node;
import io.fabric8.kubernetes.api.model.NodeAddress;
import io.fabric8.kubernetes.api.model.NodeAddressBuilder;
import io.fabric8.kubernetes.api.model.NodeBuilder;
import io.fabric8.kubernetes.api.model.NodeConditionBuilder;
import io.fabric8.kubernetes.api.model.NodeStatusBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.Arrays;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 节点地址窄投影：只回 name + InternalIP/ExternalIP + Ready —— 容量/标签/污点/Pod 数一概不出。
 * 消费者是租户可达的工作负载列表页（点 nodePort 直连），不是节点管理页。
 */
class CoreV1NodeAddressesTest {

    private final CoreV1NodeOperations ops = new CoreV1NodeOperations(mock(KubernetesClient.class), null);

    private Node node(String name, String internalIp, String externalIp, String readyStatus) {
        NodeStatusBuilder st = new NodeStatusBuilder();
        if (internalIp != null) {
            st.addToAddresses(new NodeAddressBuilder().withType("InternalIP").withAddress(internalIp).build());
        }
        if (externalIp != null) {
            st.addToAddresses(new NodeAddressBuilder().withType("ExternalIP").withAddress(externalIp).build());
        }
        if (readyStatus != null) {
            st.addToConditions(new NodeConditionBuilder().withType("Ready").withStatus(readyStatus).build());
        }
        return new NodeBuilder().withNewMetadata().withName(name).endMetadata().withStatus(st.build()).build();
    }

    /** 两种视图按地址类型独立选择 IP，双栈优先 IPv4，同一族保持最后一个有效值。 */
    @Test
    void fullAndTenantViewsSelectTheSameIpsWithoutLeakingNodeFields() {
        Node live = node("dual", null, null, "True");
        live.getMetadata().getLabels().put("nvidia.com/gpu.present", "true");
        live.getStatus().setAddresses(List.of(
                address("InternalIP", "10.0.0.1"), address("InternalIP", "10.0.0.2"),
                address("InternalIP", "fd00::1"), address("ExternalIP", "2001:db8::1"),
                address("ExternalIP", "192.0.2.10"), address("ExternalIP", " "), address("Hostname", "host")));

        NodeAddressDTO tenant = assertBothIps(live, "10.0.0.2", "192.0.2.10");
        JsonNode payload = new JsonMapperConfig().jsonMapper().valueToTree(tenant);
        assertThat(payload.propertyNames()).containsExactlyInAnyOrder("name", "internalIp", "externalIp", "ready");
    }

    /** 只有 IPv6 时保留原始字面量，不能把主机名、空值或带端口的字符串当成 IP。 */
    @Test
    void skipsInvalidAddressesAndNullRowsWithoutCrossFilling() {
        Node live = node("v6", null, null, null);
        live.getStatus().setAddresses(Arrays.asList(null, address("InternalIP", "fd00::1"),
                address("InternalIP", "fd00::2"), address("InternalIP", "999.0.0.1"),
                address("ExternalIP", null), address("ExternalIP", "host.example"),
                address("ExternalIP", "[fd00::3]:80"), address("ExternalIP", "fe80::1%eth0")));
        live.getStatus().setConditions(Arrays.asList(null,
                new NodeConditionBuilder().withType("Ready").withStatus("True").build(), null));

        assertThat(assertBothIps(live, "fd00::2", null).getReady()).isTrue();
    }

    /** 详情保留最后一条 Ready 原文，租户布尔标记仍然只认精确的 True。 */
    @ParameterizedTest
    @CsvSource({"True,true", "False,false", "Unknown,false", "true,false", ",false"})
    void lastReadyConditionWinsInBothViews(String status, boolean expected) {
        Node live = node("ready", null, null, expected ? "False" : "True");
        live.getStatus().getConditions().add(new NodeConditionBuilder().withType("Ready").withStatus(status).build());
        assertThat(new CoreV1NodeConverter().revert(live).getStatus()).isEqualTo(status);
        assertThat(ops.projectAddresses(List.of(live)).getFirst().getReady()).isEqualTo(expected);
    }

    private NodeAddressDTO assertBothIps(Node live, String internal, String external) {
        NodeDTO full = new CoreV1NodeConverter().revert(live);
        NodeAddressDTO tenant = ops.projectAddresses(List.of(live)).getFirst();
        assertThat(full.getInternalIp()).isEqualTo(internal);
        assertThat(full.getExternalIp()).isEqualTo(external);
        assertThat(tenant.getInternalIp()).isEqualTo(internal);
        assertThat(tenant.getExternalIp()).isEqualTo(external);
        return tenant;
    }

    private NodeAddress address(String type, String ip) {
        return new NodeAddressBuilder().withType(type).withAddress(ip).build();
    }

    /** 不完整列表里的空项不能阻断其他节点的租户直连。 */
    @Test
    void missingRowsDoNotHideOtherNodes() {
        assertThat(ops.projectAddresses(null)).isEmpty();
        assertThat(ops.projectAddresses(Arrays.asList(null, node("ok", "10.0.0.1", null, null))))
                .extracting(NodeAddressDTO::getName).containsExactly("ok");
    }

    @Test
    void projects_name_and_both_ips() {
        List<NodeAddressDTO> out = ops.projectAddresses(List.of(
                node("n1", "10.0.0.11", "1.2.3.4", "True"),
                node("n2", "10.0.0.12", null, "True")));

        assertThat(out).hasSize(2);
        assertThat(out.get(0).getName()).isEqualTo("n1");
        assertThat(out.get(0).getInternalIp()).isEqualTo("10.0.0.11");
        assertThat(out.get(0).getExternalIp()).isEqualTo("1.2.3.4");
        // 没有 ExternalIP 的节点：外网字段留空，不是回填内网
        assertThat(out.get(1).getExternalIp()).isNull();
        assertThat(out.get(1).getInternalIp()).isEqualTo("10.0.0.12");
    }

    @Test
    void ready_flag_comes_from_Ready_condition() {
        List<NodeAddressDTO> out = ops.projectAddresses(List.of(
                node("up", "10.0.0.11", null, "True"),
                node("down", "10.0.0.12", null, "False"),
                node("unknown", "10.0.0.13", null, "Unknown")));

        assertThat(out).extracting(NodeAddressDTO::getReady).containsExactly(true, false, false);
    }

    /** 节点刚注册、status 还没填：不能 NPE，两个 IP 都为 null（前端会跳过它） */
    @Test
    void node_without_status_yields_null_ips() {
        Node bare = new NodeBuilder().withNewMetadata().withName("bare").endMetadata().build();

        List<NodeAddressDTO> out = ops.projectAddresses(List.of(bare));

        assertThat(out).hasSize(1);
        assertThat(out.get(0).getName()).isEqualTo("bare");
        assertThat(out.get(0).getInternalIp()).isNull();
        assertThat(out.get(0).getExternalIp()).isNull();
        assertThat(out.get(0).getReady()).isFalse();
    }
}
