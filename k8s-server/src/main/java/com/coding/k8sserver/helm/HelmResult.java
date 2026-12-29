package com.coding.k8sserver.helm;

/**
 * Helm 及清单执行结果。命令输出供内部解析，失败提示单独传递。
 *
 * @param ok 操作是否成功
 * @param exitCode 进程退出码，未取得退出码时为 -1
 * @param output 原始输出，可能含清单或内部地址，不直接用于错误提示
 * @param failureHint 平台已确认的就绪、恢复或回滚信息，无安全提示时为空
 */
public record HelmResult(boolean ok, int exitCode, String output, String failureHint) {

    /** 原始进程结果默认没有可直接展示的失败原因。 */
    public HelmResult(boolean ok, int exitCode, String output) {
        this(ok, exitCode, output, null);
    }

    /** 仅用于平台自己生成的提示，禁止传入命令输出或异常消息。 */
    public static HelmResult failed(String hint) {
        return new HelmResult(false, -1, hint, hint);
    }

    /** 失败时保留执行阶段和已确认的处理结果。普通命令错误仅补充退出码。 */
    public String failureMessage(String stage) {
        if (failureHint != null && !failureHint.isBlank()) {
            return stage + "：" + failureHint;
        }
        return exitCode > 0 ? stage + "（退出码 " + exitCode + "）" : stage;
    }
}
