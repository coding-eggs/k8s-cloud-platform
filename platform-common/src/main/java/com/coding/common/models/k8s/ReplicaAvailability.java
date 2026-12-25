package com.coding.common.models.k8s;

/** 业务入口使用的副本判据。安装验收、滚动更新完成及设备分配另行检查。 */
public final class ReplicaAvailability {
    private ReplicaAvailability() {}

    public static final String NODE_NOTICE = "，仍可使用，未就绪节点上的功能可能受限";
    public static final String SERVICE_NOTICE = "，仍可使用，服务容量可能受限";

    /** 判断当前副本是否能够提供服务。 */
    public static boolean serving(Integer ready, Integer desired) {
        return ready != null && desired != null && ready > 0 && desired > 0;
    }

    /** 生成只有部分副本可用时的提示。 */
    public static String partialWarning(String label, Integer ready, Integer desired, boolean node) {
        if (!serving(ready, desired) || ready >= desired) {
            return null;
        }
        return label + " 部分就绪（" + ready + "/" + desired + "）" + (node ? NODE_NOTICE : SERVICE_NOTICE);
    }
}
