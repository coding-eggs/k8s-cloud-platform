package com.coding.k8sserver.middleware;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.dsl.ExecWatch;
import java.io.OutputStream;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/**
 * 在 Pod 里跑一条命令（用户管理里只有 MySQL 需要：它的 operator 没有声明式用户字段）。
 *
 * <p>MySQL 口令和 SQL 经标准输入传递。等待退出码最多 15 秒，错误输出可能回显口令或 SQL。
 */
final class PodExec {

    private static final long TIMEOUT_SECONDS = 15;

    private PodExec() {
    }

    /**
     * @param stdin 需要喂给命令标准输入的内容（可为 null）
     * @return 标准输出
     */
    static String run(KubernetesClient client, String namespace, String pod, String container,
                      String stdin, String... command) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ExecWatch watch = client.pods().inNamespace(namespace).withName(pod)
                .inContainer(container)
                .redirectingInput()
                .writingOutput(out)
                .writingError(OutputStream.nullOutputStream())
                .exec(command)) {
            if (stdin != null) {
                watch.getInput().write(stdin.getBytes(StandardCharsets.UTF_8));
                watch.getInput().flush();
            }
            Integer code = watch.exitCode().get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            if (code == null || code != 0) {
                throw new CloudPlatformException(EnumResponseType.ERROR,
                        "在 Pod 中执行命令失败（exit " + code + "）");
            }
            return out.toString(StandardCharsets.UTF_8);
        } catch (CloudPlatformException e) {
            throw e;
        } catch (Exception e) {
            throw FailureDiagnostics.technical(EnumResponseType.ERROR,
                    "在 Pod 中执行命令失败，请核对 Pod 状态和执行权限", e);
        }
    }
}
