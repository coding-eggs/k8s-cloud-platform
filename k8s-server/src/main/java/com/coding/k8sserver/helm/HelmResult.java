package com.coding.k8sserver.helm;

/**
 * helm 一次调用的结果。{@code ok=false} 时 exitCode 与脱敏后的输出都保留，便于写进操作记录。
 *
 * @param ok Helm 命令是否成功
 * @param exitCode 进程退出码
 * @param output 命令输出
 */
public record HelmResult(boolean ok, int exitCode, String output) {
}
