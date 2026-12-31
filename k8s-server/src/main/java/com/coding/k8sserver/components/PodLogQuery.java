package com.coding.k8sserver.components;

import com.coding.common.exception.EnumResponseType;
import com.coding.common.exception.FailureDiagnostics;
import io.fabric8.kubernetes.api.model.Status;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.dsl.BytesLimitTerminateTimeTailPrettyLoggable;
import io.fabric8.kubernetes.client.dsl.Loggable;
import io.fabric8.kubernetes.client.dsl.TimeTailPrettyLoggable;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Objects;

/**
 * 两处 Pod 日志端点（命名空间域 / 集群域）共用的一小块：把「取哪一份日志」拼成 fabric8 的查询链。
 *
 * <p>⚠️ 这里藏着两件只有这一处知道的事，所以宁可单独成类、也不在两边各抄一遍：
 *
 * <ol>
 *   <li><b>fabric8 里 {@code previous} 叫 {@code terminated()}</b>。实测反编译
 *       （kubernetes-client 7.6.1）：{@code terminated()} →
 *       {@code PodOperationContext.withTerminatedStatus(true)} → 拼进 URL 的是
 *       <b>{@code &previous=true}</b>。Java 侧没有 {@code previous()} 这个方法名可猜。</li>
 *   <li><b>{@code terminated()} 会让链"降级"</b>：它返回 {@link TimeTailPrettyLoggable}，
 *       而 {@code limitBytes} 与 {@code terminated} 都挂在
 *       {@link BytesLimitTerminateTimeTailPrettyLoggable} 上 —— 调了任一个就再也够不到另一个。
 *       两处端点本来都不用 {@code limitBytes}（它们靠 {@code transferTo} 直出流），所以无影响；
 *       <b>但别顺手加</b>，加了直接编译不过。</li>
 * </ol>
 */
public final class PodLogQuery {

    private PodLogQuery() {
    }

    /**
     * 开链：恒带 timestamps —— 每行加 RFC3339Nano 前缀，前端据此做增量游标、展示时剥掉还原原始日志。
     */
    public static BytesLimitTerminateTimeTailPrettyLoggable open(
            KubernetesClient client, String namespace, String pod, String container) {
        return client.pods()
                .inNamespace(namespace)
                .withName(pod)
                .inContainer(container)
                .usingTimestamps();
    }

    /**
     * 要不要「上一次终止的容器实例」。false 时**原样返回**，一个方法都不多调。
     */
    public static TimeTailPrettyLoggable withPrevious(BytesLimitTerminateTimeTailPrettyLoggable loggable,
                                                      boolean previous) {
        return previous ? loggable.terminated() : loggable;
    }

    /**
     * 按 sinceTime、tailLines、sinceSeconds、全量的优先级直接写出日志。
     * 打开日志流时集群拒绝请求，仍通过业务异常返回原因，避免将错误信息写入容器日志。
     */
    public static void stream(TimeTailPrettyLoggable loggable, String sinceTime, Integer tailLines,
                              Integer sinceSeconds, OutputStream out) throws IOException {
        try {
            Loggable selected;
            if (StringUtils.hasText(sinceTime)) {
                selected = loggable.sinceTime(sinceTime).withPrettyOutput();
            } else if (tailLines != null) {
                selected = loggable.tailingLines(tailLines).withPrettyOutput();
            } else if (sinceSeconds != null) {
                selected = loggable.sinceSeconds(sinceSeconds).withPrettyOutput();
            } else {
                selected = loggable.withPrettyOutput();
            }
            // 客户端断开时也关闭本次打开的集群日志流，响应输出流由 Web 容器管理。
            try (InputStream source = selected.getLogInputStream()) {
                source.transferTo(out);
            }
        } catch (KubernetesClientException e) {
            // 保持日志接口的业务码，异常原文不进入响应或诊断日志。
            throw FailureDiagnostics.technical(EnumResponseType.ERROR, k8sMessage(e), e);
        }
    }

    /** 只用集群原文识别有明确含义的原因，客户端只接收固定提示。 */
    private static String k8sMessage(KubernetesClientException failure) {
        Status status = failure.getStatus();
        String detail = status == null ? null : status.getMessage();
        if (!StringUtils.hasText(detail)) {
            detail = Objects.toString(failure.getMessage(), "");
        }
        if (failure.getCode() == 403) {
            return "无权限读取 Pod 日志";
        }
        if (detail.contains("previous terminated container") && detail.contains("not found")) {
            return "该容器没有上一次运行日志";
        }
        if (detail.contains("is waiting to start")) {
            return "容器尚未启动，暂时无法读取日志";
        }
        if (failure.getCode() == 404) {
            return "Pod 或对应日志不存在，请刷新后重试";
        }
        return "Pod 日志读取失败，请稍后重试";
    }
}
