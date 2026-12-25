package com.coding.gateway.docs;

import com.coding.gateway.route.PlatformRouteProperties.Route;
import com.coding.gateway.route.PlatformRouteResolver;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatcher;
import org.springframework.security.web.server.util.matcher.ServerWebExchangeMatchers;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.server.ResponseStatusException;
import reactor.core.publisher.Mono;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static com.coding.common.components.permission.PlatformServices.API;
import static com.coding.common.components.permission.PlatformServices.AUTH;

/** 只读取固定上游的 OpenAPI，业务请求仍走原来的路由与权限链。 */
@Tag(name = "网关接口文档")
@RestController
@ConditionalOnProperty(name = "platform.gateway.docs-enabled", havingValue = "true")
public class GatewayDocsController {
    private static final String CONFIG = "/v3/api-docs/swagger-config";
    private static final String API_DOC = "/v3/api-docs/" + API;
    private static final String AUTH_DOC = "/v3/api-docs/" + AUTH;

    private final PlatformRouteResolver routes;
    private final WebClient client = WebClient.builder()
            .codecs(c -> c.defaultCodecs().maxInMemorySize(16 * 1024 * 1024))
            .build();

    public GatewayDocsController(PlatformRouteResolver routes) {
        this.routes = routes;
    }

    /** 仅匹配文档页面、静态资源和固定文档入口的 GET 请求。 */
    public static ServerWebExchangeMatcher publicResources() {
        return ServerWebExchangeMatchers.pathMatchers(HttpMethod.GET, "/doc.html", "/webjars/**",
                CONFIG, API_DOC, AUTH_DOC);
    }

    /** 获取 Knife4j 文档分组和访问地址。 */
    @Operation(summary = "获取 Knife4j 文档分组和访问地址")
    @GetMapping(CONFIG)
    public Map<String, ?> config() {
        return Map.of("urls", List.of(
                Map.of("name", "平台业务服务", "url", API_DOC),
                Map.of("name", "认证授权服务", "url", AUTH_DOC)));
    }

    /** 获取平台业务服务的 OpenAPI 文档。 */
    @Operation(summary = "获取平台业务服务的 OpenAPI 文档")
    @GetMapping(API_DOC)
    public Mono<ObjectNode> api() {
        return document(API);
    }

    /** 获取认证授权服务的 OpenAPI 文档。 */
    @Operation(summary = "获取认证授权服务的 OpenAPI 文档")
    @GetMapping(AUTH_DOC)
    public Mono<ObjectNode> auth() {
        return document(AUTH);
    }

    private Mono<ObjectNode> document(String service) {
        List<Route> upstream = routes.routes().stream().filter(r -> service.equals(r.service())).toList();
        if (upstream.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE, "未配置文档上游");
        }
        Route route = upstream.getFirst();
        // 新建请求，不向上游传递浏览器的 Cookie、Authorization 或查询参数。
        return client.get().uri(route.uri().resolve(route.contextPath() + "/v3/api-docs"))
                .accept(MediaType.APPLICATION_JSON)
                .retrieve().bodyToMono(ObjectNode.class)
                .filter(doc -> doc.path("openapi").isString() && doc.path("paths").isObject())
                .switchIfEmpty(Mono.error(new IllegalStateException("上游未返回 OpenAPI 文档")))
                .timeout(Duration.ofSeconds(15))
                .map(doc -> externalize(doc, upstream))
                .onErrorMap(e -> new ResponseStatusException(HttpStatus.BAD_GATEWAY, service + " 文档不可用", e));
    }

    private ObjectNode externalize(ObjectNode doc, List<Route> upstream) {
        ObjectNode paths = doc.objectNode();
        Route first = upstream.getFirst();
        doc.path("paths").properties().forEach(entry -> {
            String path = entry.getKey();
            // 认证管理接口走网关；其余认证接口仍由 Web 代理的 /auth/ 提供。
            String external = upstream.stream()
                    .filter(r -> path.startsWith(r.internalPrefix()))
                    .map(r -> r.externalPrefix() + path.substring(r.internalPrefix().length()))
                    .findFirst().orElse(null);
            if (external != null) {
                paths.set(external, entry.getValue());
            } else if (AUTH.equals(first.service()) && !path.startsWith("/internal/")) {
                paths.set(first.contextPath() + path, entry.getValue());
            }
        });
        doc.set("paths", paths);
        doc.putArray("servers").addObject().put("url", "/");
        return doc;
    }
}
