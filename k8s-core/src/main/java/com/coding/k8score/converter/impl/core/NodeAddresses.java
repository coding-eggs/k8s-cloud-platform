package com.coding.k8score.converter.impl.core;

import io.fabric8.kubernetes.api.model.NodeAddress;
import io.netty.util.NetUtil;

import java.util.List;

/** 节点管理和租户直连共用的地址选择规则，只读取 status.addresses。 */
public final class NodeAddresses {

    private NodeAddresses() {}

    /**
     * 同类型的地址优先选 IPv4，只有 IPv6 时保留原始字面量，同一地址族沿用最后一条有效值。
     *
     * @param addresses 节点上报的地址列表
     * @param type 要读取的地址类型，InternalIP 或 ExternalIP
     * @return 选中的 IP，没有有效地址时返回 null
     */
    public static String preferredIp(List<NodeAddress> addresses, String type) {
        if (addresses == null) {
            return null;
        }
        String ipv4 = null;
        String ipv6 = null;
        for (NodeAddress address : addresses) {
            if (address == null || !type.equals(address.getType()) || address.getAddress() == null) {
                continue;
            }
            String ip = address.getAddress();
            // 只接受裸 IP，不解析主机名，也不把端口括号或本机接口名带到其他客户端。
            if (NetUtil.isValidIpV4Address(ip)) {
                ipv4 = ip;
            } else if (!ip.startsWith("[") && !ip.contains("%") && NetUtil.isValidIpV6Address(ip)) {
                ipv6 = ip;
            }
        }
        return ipv4 != null ? ipv4 : ipv6;
    }
}
