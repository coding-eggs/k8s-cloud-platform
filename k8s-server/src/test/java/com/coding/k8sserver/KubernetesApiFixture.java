package com.coding.k8sserver;

import com.sun.net.httpserver.HttpServer;
import io.fabric8.kubernetes.client.ConfigBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientBuilder;
import io.fabric8.kubernetes.client.utils.KubernetesSerialization;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Loopback Kubernetes API with explicit fixtures for reads and server-side apply dry-runs. */
public final class KubernetesApiFixture implements AutoCloseable {
    private record Reply(int status,String json) {}
    private final Map<String,Reply> dryRuns = new ConcurrentHashMap<>();
    private final Map<String,Reply> paths = new ConcurrentHashMap<>();
    private final HttpServer server;
    private final KubernetesSerialization json = new KubernetesSerialization();
    public final KubernetesClient client;

    public KubernetesApiFixture() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/", exchange -> {
            var responses = "PATCH".equals(exchange.getRequestMethod()) && exchange.getRequestURI().getQuery() != null
                    && exchange.getRequestURI().getQuery().contains("dryRun=All") ? dryRuns : paths;
            var reply = responses == paths && !"GET".equals(exchange.getRequestMethod()) ? new Reply(405,"{}")
                    : responses.getOrDefault(exchange.getRequestURI().getPath(),new Reply(404,"{}"));
            byte[] data = reply.json().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(reply.status(),data.length);
            try (var out = exchange.getResponseBody()) { out.write(data); }
        });
        server.start();
        client = new KubernetesClientBuilder().withConfig(new ConfigBuilder()
                .withMasterUrl("http://127.0.0.1:" + server.getAddress().getPort()).build()).build();
    }

    public void get(String path, Object body) { paths.put(path,new Reply(200,json.asJson(body))); }
    public void dryRunApply(String path, Object body) { dryRuns.put(path, new Reply(200,json.asJson(body))); }
    public void forbid(String path) { paths.put(path,new Reply(403,"{\"kind\":\"Status\",\"apiVersion\":\"v1\",\"code\":403,\"reason\":\"Forbidden\"}")); }
    @Override public void close() { client.close(); server.stop(0); }
}
