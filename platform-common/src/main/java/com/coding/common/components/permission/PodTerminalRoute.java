package com.coding.common.components.permission;

/** 关联租户和集群终端的访问路径与所需权限。 */
public enum PodTerminalRoute {
    TENANT("/ws/pod/exec", "tenant:pod:exec"),
    CLUSTER("/ws/cluster/pod/exec", "platform:pod:exec");

    private final String path;
    private final String permission;

    PodTerminalRoute(String path, String permission) {
        this.path = path;
        this.permission = permission;
    }

    /** 返回终端会话对应的路由路径。 */
    public String path() { return path; }
    /** 返回建立此类终端会话所需的权限。 */
    public String permission() { return permission; }
}
