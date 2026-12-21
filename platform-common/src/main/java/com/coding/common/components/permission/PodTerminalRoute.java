package com.coding.common.components.permission;

public enum PodTerminalRoute {
    TENANT("/ws/pod/exec", "tenant:pod:exec"),
    CLUSTER("/ws/cluster/pod/exec", "platform:pod:exec");

    private final String path;
    private final String permission;

    PodTerminalRoute(String path, String permission) {
        this.path = path;
        this.permission = permission;
    }

    public String path() { return path; }
    public String permission() { return permission; }
}
