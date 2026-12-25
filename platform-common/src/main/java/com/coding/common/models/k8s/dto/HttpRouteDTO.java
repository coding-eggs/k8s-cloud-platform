package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import com.coding.common.models.k8s.BaseResources;
import lombok.Data;
import lombok.EqualsAndHashCode;

import java.util.List;

/**
 * HTTPRoute DTO（{@code gateway.networking.k8s.io/v1}，**命名空间级**、租户域）。7 类里结构最复杂的一个。
 * <p>端点走 k8s-server {@code /httproutes}（分配表三元组边界）。
 *
 * <h2>为什么必须 fetch-overlay</h2>
 * CRD 里 {@code spec.rules}（无 listType 标记 → 默认 atomic）、{@code rule.matches}、
 * {@code rule.filters}、{@code rule.backendRefs}、{@code spec.parentRefs} <b>都是 atomic list</b>。
 * 对 atomic list，SSA 把整个列表当一个值拥有 —— 平台 apply 一次不带某个子字段，该子字段就被抹掉
 * （memory: fabric8-ssa-generic-crd 记的同一个坑）。因此本 DTO 建模的是<b>核心集</b>，
 * 其余一律靠 {@code HttpRouteConverter.convertForUpdate} 的 overlay 原样带回。未建模项：
 * <ul>
 *   <li>rule 级：{@code timeouts}、{@code retry}、{@code sessionPersistence}（{@code name} 已建模）</li>
 *   <li>filter 级：{@code CORS}、{@code ExternalAuth} 两种 type（overlay 按 type 保住整个元素）</li>
 *   <li>match 级：未建模的兄弟键（overlay 逐元素覆盖建模键，其余保留）</li>
 *   <li>{@code requestMirror.percent} 已建模；{@code requestMirror.fraction} 未建模</li>
 * </ul>
 */
@Schema(description = "Gateway API 的 HTTP 路由配置与状态")
@Data
@EqualsAndHashCode(callSuper = true)
public class HttpRouteDTO extends BaseResources {

    /** spec.parentRefs（可空；空 = 不挂任何父资源，仅"MESH"消费者路由会这样用） */
    @Schema(description = "spec.parentRefs（可空；空 = 不挂任何父资源，仅\"MESH\"消费者路由会这样用）")
    private List<ParentRefDTO> parentRefs;

    /** spec.hostnames（空 = 所有主机名） */
    @Schema(description = "spec.hostnames（空 = 所有主机名）")
    private List<String> hostnames;

    /** spec.rules */
    @Schema(description = "路由规则")
    private List<Rule> rules;

    /** status.parents（只读）：各父资源对本 Route 的接受情况。与其余 4 类 Route 共用 {@link RouteParentStatusDTO} */
    @Schema(description = "status.parents（只读）：各父资源对本 Route 的接受情况")
    private List<RouteParentStatusDTO> parentStatuses;

    /** 创建时间（仅查询返回，ISO-8601 字符串） */
    @Schema(description = "创建时间（仅查询返回，ISO-8601 字符串）")
    private String creationTime;

    /** spec.rules[] 项 */
    @Data
    @Schema(name = "HttpRouteRule", description = "HTTP 路由的匹配、过滤与后端转发规则")
    public static class Rule {

        /** rule 名（可选，本 Route 内唯一）。已建模：v1 起 rule 可命名，UI 直接可编辑 */
        @Schema(description = "rule 名（可选，本 Route 内唯一）")
        private String name;

        /** 匹配条件（空 = 匹配全部请求；CRD 默认 {@code path: {type: PathPrefix, value: /}}） */
        @Schema(description = "匹配条件（空 = 匹配全部请求；CRD 默认 path: {type: PathPrefix, value: /}）")
        private List<Match> matches;

        /** 过滤器（同一 type 至多一个；RequestRedirect 与 URLRewrite 互斥） */
        @Schema(description = "过滤器（同一 type 至多一个；RequestRedirect 与 URLRewrite 互斥）")
        private List<Filter> filters;

        /** 后端（空 = 400；Service 引用必须给 port） */
        @Schema(description = "后端（空 = 400；Service 引用必须给 port）")
        private List<BackendRefDTO> backendRefs;

    }

    /** rule.matches[] 项：四个维度 AND。 */
    @Data
    @Schema(name = "HttpRouteMatch", description = "HTTP 请求匹配条件")
    public static class Match {

        @Schema(description = "路径匹配条件")
        private PathMatch path;

        /** HTTP 方法（GET/POST/…） */
        @Schema(description = "HTTP 方法（GET/POST/…）")
        private String method;

        @Schema(description = "请求头匹配条件")
        private List<HeaderMatch> headers;

        @Schema(description = "查询参数匹配条件")
        private List<QueryParamMatch> queryParams;

    }

    /** 路径匹配：{@code type} = Exact / PathPrefix / RegularExpression。 */
    @Schema(description = "HTTP 请求路径匹配条件")
    @Data
    public static class PathMatch {

        @Schema(description = "路径匹配方式")
        private String type;

        @Schema(description = "待匹配的路径值")
        private String value;

    }

    /** 请求头匹配：{@code type} = Exact（缺省）/ RegularExpression。 */
    @Data
    @Schema(name = "HttpRouteHeaderMatch", description = "HTTP 请求头匹配条件")
    public static class HeaderMatch {

        @Schema(description = "请求头匹配方式")
        private String type;

        /** 头名（必填；大小写不敏感） */
        @Schema(description = "头名（必填；大小写不敏感）")
        private String name;

        /** 匹配值（必填） */
        @Schema(description = "匹配值（必填）")
        private String value;

    }

    /** 查询参数匹配：{@code type} = Exact（缺省）/ RegularExpression。 */
    @Schema(description = "HTTP 查询参数匹配条件")
    @Data
    public static class QueryParamMatch {

        @Schema(description = "查询参数匹配方式")
        private String type;

        /** 参数名（必填） */
        @Schema(description = "参数名（必填）")
        private String name;

        /** 匹配值（必填） */
        @Schema(description = "匹配值（必填）")
        private String value;

    }

    /**
     * rule.filters[] 项：{@code type} 决定哪个体生效。
     * <p>已建模 5 种 type；{@code CORS} / {@code ExternalAuth} 未建模 —— overlay 按 type 保留整个元素，
     * 因此存量对象里的 CORS filter 不会因为平台编辑而消失（前端只在 YAML tab 里看得到它）。
     */
    @Data
    @Schema(name = "HttpRouteFilter", description = "HTTP 路由过滤器配置")
    public static class Filter {

        /** RequestHeaderModifier / ResponseHeaderModifier / RequestRedirect / URLRewrite / RequestMirror / ExtensionRef */
        @Schema(description = "类型（RequestHeaderModifier / ResponseHeaderModifier / RequestRedirect / URLRewrite / RequestMirror / ExtensionRef）")
        private String type;

        @Schema(description = "请求头修改规则")
        private HeaderFilter requestHeaderModifier;

        @Schema(description = "响应头修改规则")
        private HeaderFilter responseHeaderModifier;

        @Schema(description = "请求重定向规则")
        private RequestRedirect requestRedirect;

        @Schema(description = "URL 重写规则")
        private UrlRewrite urlRewrite;

        @Schema(description = "请求镜像规则")
        private RequestMirror requestMirror;

        @Schema(description = "扩展过滤器引用")
        private ExtensionRefDTO extensionRef;

    }

    /** 头操作的三种动作：set / add / remove（增减列表均可为空）。 */
    @Schema(description = "HTTP 请求头或响应头的设置、追加与移除规则")
    @Data
    public static class HeaderFilter {

        @Schema(description = "设置的请求或响应头")
        private List<HeaderValue> set;

        @Schema(description = "追加的请求或响应头")
        private List<HeaderValue> add;

        @Schema(description = "待移除的头名称")
        private List<String> remove;

    }

    /** 头名 + 值。 */
    @Schema(description = "HTTP 头名称与字段值")
    @Data
    public static class HeaderValue {

        @Schema(description = "头名称")
        private String name;

        @Schema(description = "头字段值")
        private String value;

    }

    /** RequestRedirect：{@code statusCode} 仅 301/302（缺省 302）。 */
    @Schema(description = "HTTP 请求重定向配置")
    @Data
    public static class RequestRedirect {

        /** http / https；缺省不变 */
        @Schema(description = "http / https；缺省不变")
        private String scheme;

        /** 重定向目标主机名；缺省不变 */
        @Schema(description = "重定向目标主机名；缺省不变")
        private String hostname;

        @Schema(description = "重定向路径修改规则")
        private PathModifier path;

        /** 目标端口；缺省不变 */
        @Schema(description = "目标端口；缺省不变")
        private Integer port;

        /** 301 或 302（缺省 302） */
        @Schema(description = "301 或 302（缺省 302）")
        private Integer statusCode;

    }

    /** URLRewrite：hostname 与 path 至少给一个。 */
    @Schema(description = "HTTP 请求的主机名与路径重写配置")
    @Data
    public static class UrlRewrite {

        @Schema(description = "主机名")
        private String hostname;

        @Schema(description = "路径重写规则")
        private PathModifier path;

    }

    /** 路径重写：{@code type} = ReplaceFullPath（配 replaceFullPath）/ ReplacePrefixMatch（配 replacePrefixMatch）。 */
    @Schema(description = "HTTP 路径的完整替换或前缀替换规则")
    @Data
    public static class PathModifier {

        @Schema(description = "路径修改方式")
        private String type;

        @Schema(description = "替换后的完整路径")
        private String replaceFullPath;

        @Schema(description = "替换匹配前缀的路径")
        private String replacePrefixMatch;

    }

    /**
     * RequestMirror：把匹配请求的副本转发到另一个后端（原请求照常走 backendRefs）。
     * <p>{@code backendRef} 用 {@link BackendRefDTO} 复用类型，但该位置的 CRD 语义是
     * BackendObjectReference —— <b>没有 weight</b>，converter 只输出 group/kind/name/namespace/port。
     */
    @Schema(description = "HTTP 请求镜像的目标后端配置")
    @Data
    public static class RequestMirror {

        @Schema(description = "接收镜像请求的后端引用")
        private BackendRefDTO backendRef;

        /** 镜像比例 0–100（缺省全部镜像）；与未建模的 fraction 二选一 */
        @Schema(description = "镜像比例 0–100（缺省全部镜像）；与未建模的 fraction 二选一")
        private Integer percent;

    }

    /** 返回该资源在平台 API 中的路径。 */
    @Override
    public String getApiPath() {
        return "/httproutes";
    }

}
