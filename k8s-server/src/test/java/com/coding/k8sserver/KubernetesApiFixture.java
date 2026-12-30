package com.coding.k8sserver;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Loopback Kubernetes API. Writes require explicit method and path fixtures. */
public final class KubernetesApiFixture implements AutoCloseable {
    /**
     * 向测试客户端返回的预设状态码与 JSON 内容。
     *
     * @param status 模拟的 HTTP 状态码
     * @param json 响应的 JSON 内容
     */
    private record Reply(int status,String json) {}
    private final Map<String,Reply> dryRuns = new ConcurrentHashMap<>();
    private final Map<String,Reply> paths = new ConcurrentHashMap<>();
    private final Map<String,Reply> writes = new ConcurrentHashMap<>();
    private final Map<String,String> posted = new ConcurrentHashMap<>();
    private final Map<String,Runnable> afterWrite = new ConcurrentHashMap<>();
    private final Map<String, Runnable> afterAttempt = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final KubernetesSerialization json = new KubernetesSerialization();
    public final KubernetesClient client;

    public KubernetesApiFixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            Map<String, Reply> responses = "PATCH".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getQuery() != null
                    && exchange.getRequestURI().getQuery().contains("dryRun=All") ? dryRuns : paths;
            Reply reply = responses == paths && !"GET".equals(exchange.getRequestMethod()) ? new Reply(405,"{}")
                    : responses.getOrDefault(exchange.getRequestURI().getPath(),new Reply(404,"{}"));
            String method = exchange.getRequestMethod();
            // 让本次读取先返回旧快照，下次再看到终结器处理完成的状态。
            if ("GET".equals(method)) {
                Runnable next = afterAttempt.remove("GET " + exchange.getRequestURI().getPath());
                if (next != null) {
                    next.run();
                }
            }
            if ("POST".equals(method) || "PUT".equals(method) || "DELETE".equals(method) || "PATCH".equals(method)) {
                String path = exchange.getRequestURI().getPath();
                boolean dry = exchange.getRequestURI().getQuery() != null &&
                        exchange.getRequestURI().getQuery().contains("dryRun=All");
                String key = (dry ? "DRY " : "") + method + " " + path;
                String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                posted.put(key, body);
                reply = writes.getOrDefault(key, reply);
                // 允许测试在首次冲突后切换 GET 的版本和下次写入的响应。
                Runnable attempt = afterAttempt.get(key);
                if (attempt != null) {
                    attempt.run();
                }
                if (reply.status() / 100 == 2 && afterWrite.containsKey(key)) {
                    afterWrite.get(key).run();
                }
            }
            byte[] data = reply.json().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(reply.status(),data.length);
            try (OutputStream out = exchange.getResponseBody()) { out.write(data); }
        });
        server.start();
        client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).build();
    }

    public void write(String method, String path, int status, Object body) {
        writes.put(method + " " + path, new Reply(status, json.asJson(body)));
    }
    public String written(String method, String path) { return posted.get(method + " " + path); }
    public void afterWrite(String method, String path, Runnable action) { afterWrite.put(method + " " + path, action); }
    public void afterAttempt(String method, String path, Runnable action) {
        afterAttempt.put(method + " " + path, action);
    }
    public void post(String path, Object body) { write("POST", path, 201, body); }
    public String posted(String path) { return written("POST", path); }
    public void get(String path, Object body) { paths.put(path,new Reply(200,json.asJson(body))); }
    public void dryRunApply(String path, Object body) { dryRuns.put(path, new Reply(200,json.asJson(body))); }
    public void absent(String path) { paths.remove(path); }
    public void forbid(String path) { paths.put(path,new Reply(403,"{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"code\":403,\"reason\":\"Forbidden\"}")); }
    @Override public void close() { client.close(); server.stop(0); }
}
