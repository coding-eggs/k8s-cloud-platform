package com.coding.platformapi.services.overview;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.platformapi.configs.OverviewProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 平台自身服务的健康（总览顶部「平台服务 x/y」）。
 * <p>并行 GET 各服务的 {@code /actuator/health}（auth / k8s-server 都已匿名放行 {@code /actuator/**}），
 * 每个 2s 超时；2xx 且 body 顶层 status 为 UP 才算 UP —— 只看状态码会把被网关重定向到登录页的 200 也算成健康。
 * platform-api 自身能回答这个请求，固定算 UP；platform-gateway 同理（请求经它进来）不探测、不计入，见 application.yaml。
 */
@Component
public class PlatformHealthProbe {

    private static final Duration TIMEOUT = Duration.ofSeconds(2);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    /**
     * 平台服务的可用数量和故障信息。
     *
     * @param up 可用服务数
     * @param total 探测服务总数
     * @param down 不可用服务列表
     */
    @Schema(description = "平台服务可用数量与异常服务列表")
    public record ServiceHealth(
            @Schema(description = "可用服务数") int up,
            @Schema(description = "探测服务总数") int total,
            @Schema(description = "不可用服务列表") List<String> down) {
    }

    private final Map<String, String> targets;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    /**
     * 从概览配置读取健康探测目标。地址为空的条目不参与探测，平台 API 自身始终计为可用。
     *
     * @param properties 包含服务名与健康检查地址的概览配置
     */
    @Autowired
    public PlatformHealthProbe(OverviewProperties properties) {
        this(properties.getHealthTargets());
    }

    PlatformHealthProbe(Map<String, String> targets) {
        this.targets = targets == null ? Map.of() : targets;
    }

    /** 探测平台服务健康状态。 */
    public ServiceHealth probe() {
        Map<String, CompletableFuture<Boolean>> calls = new LinkedHashMap<>();
        targets.forEach((name, url) -> {
            if (url != null && !url.isBlank()) {
                calls.put(name, check(url));
            }
        });
        List<String> down = new ArrayList<>();
        calls.forEach((name, f) -> {
            if (!f.join()) {
                down.add(name);
            }
        });
        int total = calls.size() + 1;
        return new ServiceHealth(total - down.size(), total, down);
    }

    private CompletableFuture<Boolean> check(String url) {
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(TIMEOUT).GET().build();
            return http.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    .thenApply(r -> r.statusCode() / 100 == 2 && topLevelUp(r.body()))
                    .exceptionally(e -> false);
        } catch (RuntimeException e) {
            // URL 写错（URI.create 抛）也只算 down，不让总览整页失败
            return CompletableFuture.completedFuture(false);
        }
    }

    /** 只认顶层 status（components 里嵌套的 UP 不算）；非 JSON（登录页等）算 down。 */
    static boolean topLevelUp(String body) {
        if (body == null || body.isBlank()) {
            return false;
        }
        try {
            JsonNode status = JSON.readTree(body).get("status");
            return status != null && "UP".equals(status.asString());
        } catch (RuntimeException e) {
            return false;
        }
    }
}
