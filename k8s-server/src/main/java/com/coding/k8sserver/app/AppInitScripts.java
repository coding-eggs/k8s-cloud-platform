package com.coding.k8sserver.app;

import com.coding.common.models.app.AppInitRequestDTO;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 中间件初始化的一次性 Job 模板。
 *
 * <p>规矩：<b>脚本正文一律进 ConfigMap</b>，Job 清单里只引用它 —— 这样 SQL 不会出现在
 * 操作记录/审计/日志的清单片段里；凭据一律 {@code secretKeyRef}。
 *
 * <p>{@code backoffLimit: 0}：失败由平台重试（用户能看到日志再决定），不让 K8s 自己反复跑 SQL。
 */
public final class AppInitScripts {

    private static final Set<String> SUPPORTED =
            Set.of("mysql", "postgresql", "redis", "elasticsearch", "kafka");

    /**
     * redis-cli 输出里的错误行（ERE，脚本里用 grep -E）：服务端错误前缀后必须跟空格或行尾，
     * 普通返回值（如 "ERRATA"、"ASKING"）不会误判；口令错误时 redis-cli 打印 "AUTH failed: ..." 后继续执行。
     */
    static final String REDIS_ERROR_PATTERN = "^(\\(error\\) )?((ERR|NOAUTH|WRONGPASS|WRONGTYPE|NOPERM|READONLY"
            + "|MISCONF|LOADING|EXECABORT|OOM|BUSYKEY|NOSCRIPT|BUSYGROUP|CROSSSLOT|MOVED|ASK|NOREPLICAS)( |$)"
            + "|AUTH failed)";

    private AppInitScripts() {
    }

    /** 判断中间件类型是否支持脚本初始化。 */
    public static boolean supports(String code) {
        return code != null && SUPPORTED.contains(code);
    }

    /** ConfigMap 名：带 Job 名（含版本号），重试时不撞名。 */
    public static String configMapName(AppInitRequestDTO req) {
        return req.getJobName() + "-sql";
    }

    /** 构造用于挂载初始化脚本的 ConfigMap。 */
    public static String configMapFor(AppInitRequestDTO req) {
        return """
                apiVersion: v1
                kind: ConfigMap
                metadata:
                  name: %s
                  namespace: %s
                  labels:
                    platform.coding/managed: "true"
                data:
                  payload: |
                %s
                """.formatted(configMapName(req), req.getNamespace(), indent(req.getPayload(), 4));
    }

    /** 构造执行初始化脚本的 Job。 */
    public static String jobFor(AppInitRequestDTO req) {
        String image;
        String shell;
        switch (req.getCode() == null ? "" : req.getCode()) {
            case "mysql" -> {
                image = "mysql:8.4";
                // 口令走 MYSQL_PWD（客户端只认它，认不到 $PASSWORD）；mysql 遇到第一条错误就非零退出
                shell = "MYSQL_PWD=\"$PASSWORD\" mysql -h \"$HOST\" -P \"${PORT:-3306}\" "
                        + "-u \"${USER_NAME:-root}\" < /init/payload";
            }
            case "postgresql" -> {
                image = "postgres:16";
                // psql 默认出错也继续并以 0 退出，ON_ERROR_STOP 才会让失败变成非零；口令走 PGPASSWORD
                shell = "PGPASSWORD=\"$PASSWORD\" psql -v ON_ERROR_STOP=1 -h \"$HOST\" -p \"${PORT:-5432}\" "
                        + "-U \"$USER_NAME\" -d postgres -f /init/payload";
            }
            case "redis" -> {
                image = "redis:7";
                // 从标准输入喂命令时 redis-cli 即使命令报错也以 0 退出：必须自己扫输出里的错误行。
                // 口令走 REDISCLI_AUTH（不出现在进程命令行里）；空口令不设，否则会发一条 AUTH "" 而失败
                shell = "[ -n \"$PASSWORD\" ] && export REDISCLI_AUTH=\"$PASSWORD\"; "
                        + "out=$(redis-cli -h \"$HOST\" -p \"${PORT:-6379}\" "
                        + "< /init/payload 2>&1); rc=$?; echo \"$out\"; [ $rc -eq 0 ] && "
                        + "! echo \"$out\" | grep -qE '" + REDIS_ERROR_PATTERN + "'";
            }
            case "elasticsearch" -> {
                image = "curlimages/curl:8.10.1";
                // 目标路径放 INDEX_PATH：env 叫 PATH 会覆盖容器的可执行文件搜索路径，curl 都找不到。
                // --fail-with-body（与 -f 互斥）：HTTP 4xx/5xx 让 curl 非零退出（否则报错也是 0，Job 会显示成功），
                // 同时保留 ES 的错误正文进 init_log。--data-binary 原样发送（-d 会删掉换行）。
                // https 时加 -k：ES 的 http 证书是 ECK 为集群内服务自签的，Job 里没有这张 CA，
                // 流量只在集群内；URL 的协议取自实例的 TLS 开关，不写死。
                shell = "K=\"\"; case \"$URL\" in https://*) K=\"-k\";; esac; "
                        + "curl -sS --fail-with-body $K -u \"elastic:$PASSWORD\" -X PUT \"$URL$INDEX_PATH\" "
                        + "-H 'Content-Type: application/json' --data-binary @/init/payload";
            }
            case "kafka" -> {
                image = "apache/kafka:3.9.0";
                // 每行 topic:partitions:replicas；--if-not-exists 保证可重试
                // 循环的退出码只是最后一条命令的：前面的 topic 失败会被吞掉，所以逐条记下来最后统一退出
                shell = "rc=0; while IFS=: read -r t p r; do "
                        + "[ -z \"$t\" ] && continue; "
                        + "/opt/kafka/bin/kafka-topics.sh --bootstrap-server \"$BOOTSTRAP\" --create --if-not-exists "
                        + "--topic \"$t\" --partitions \"${p:-1}\" --replication-factor \"${r:-1}\" || rc=1; "
                        + "done < /init/payload; exit $rc";
            }
            default -> throw new IllegalArgumentException("不支持初始化：" + req.getCode());
        }

        return """
                apiVersion: batch/v1
                kind: Job
                metadata:
                  name: %s
                  namespace: %s
                  labels:
                    platform.coding/managed: "true"
                spec:
                  backoffLimit: 0
                  activeDeadlineSeconds: 600
                  ttlSecondsAfterFinished: 3600
                  template:
                    metadata:
                      labels:
                        platform.coding/managed: "true"
                    spec:
                      automountServiceAccountToken: false
                      restartPolicy: Never
                      containers:
                        - name: init
                          image: %s
                          command: ["/bin/sh", "-c"]
                          args:
                            - %s
                %s          volumeMounts:
                            - name: script
                              mountPath: /init
                      volumes:
                        - name: script
                          configMap:
                            name: %s
                """.formatted(req.getJobName(), req.getNamespace(), image, quote(shell),
                envBlock(req), configMapName(req));
    }

    /** 普通变量 + 凭据引用；没有凭据的中间件（kafka）只出普通变量。 */
    private static String envBlock(AppInitRequestDTO req) {
        Map<String, String> env = new LinkedHashMap<>(req.getEnv() == null ? Map.of() : req.getEnv());
        StringBuilder sb = new StringBuilder("          env:\n");
        boolean any = false;
        for (Map.Entry<String, String> e : env.entrySet()) {
            sb.append("            - name: ").append(e.getKey()).append('\n')
                    .append("              value: ").append(quote(e.getValue())).append('\n');
            any = true;
        }
        if (req.getSecretName() != null && !req.getSecretName().isBlank()) {
            if (req.getUsername() != null && !req.getUsername().isBlank()) {
                sb.append("            - name: USER_NAME\n")
                        .append("              value: ").append(quote(req.getUsername())).append('\n');
                any = true;
            } else if (req.getUsernameKey() != null && !req.getUsernameKey().isBlank()) {
                sb.append("            - name: USER_NAME\n")
                        .append("              valueFrom:\n")
                        .append("                secretKeyRef:\n")
                        .append("                  name: ").append(req.getSecretName()).append('\n')
                        .append("                  key: ").append(req.getUsernameKey()).append('\n');
                any = true;
            }
            String passwordKey = req.getPasswordKey() == null || req.getPasswordKey().isBlank()
                    ? "password" : req.getPasswordKey();
            sb.append("            - name: PASSWORD\n")
                    .append("              valueFrom:\n")
                    .append("                secretKeyRef:\n")
                    .append("                  name: ").append(req.getSecretName()).append('\n')
                    .append("                  key: ").append(passwordKey).append('\n');
            any = true;
        }
        return any ? sb.toString() : "";
    }

    private static String indent(String text, int spaces) {
        String pad = " ".repeat(spaces);
        return (text == null ? "" : text).lines().map(l -> pad + l)
                .reduce((a, b) -> a + "\n" + b).orElse(pad);
    }

    private static String quote(String value) {
        return "\"" + (value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"")) + "\"";
    }
}
