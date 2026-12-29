package com.coding.common.models.k8s.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;
import java.util.Comparator;
import java.util.Locale;

/** 定义资源检索结果及命中项的排序规则。 */
public final class ResourceSearch {
    private ResourceSearch() {}
    /**
     * 资源检索的范围和关键词。
     *
     * @param clusterId 集群标识
     * @param tenantId 租户标识
     * @param namespace 命名空间名称
     * @param keyword 检索关键词
     * @param kind 资源类型
     */
    @Schema(name = "ResourceSearchQuery", description = "集群资源检索范围、关键词与资源类型")
    public record Query(
            @Schema(description = "集群标识") String clusterId,
            @Schema(description = "租户标识") String tenantId,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "检索关键词") String keyword,
            @Schema(description = "资源类型") String kind) {
        /**
         * 校验集群标识和检索词，长度限制按去除首尾空白前的原始关键词计算。
         *
         * @return 去除首尾空白并按 {@code Locale.ROOT} 转为小写的关键词
         * @throws IllegalArgumentException 集群标识或关键词为空白、缺失，或原始关键词长度超过 128
         */
        public String term() {
            if (clusterId == null || clusterId.isBlank() || keyword == null || keyword.isBlank() || keyword.length() > 128) {
                throw new IllegalArgumentException("请选择集群并输入资源名称");
            }
            return keyword.strip().toLowerCase(Locale.ROOT);
        }
    }
    /**
     * 匹配关键词的单个资源。
     *
     * @param name 命中的资源名称
     * @param kind 资源类型
     * @param namespace 命名空间名称
     * @param id 资源标识
     */
    @Schema(description = "资源检索命中的单个对象")
    public record Hit(
            @Schema(description = "命中的资源名称") String name,
            @Schema(description = "资源类型") String kind,
            @Schema(description = "命名空间名称") String namespace,
            @Schema(description = "资源标识") String id) {}
    /**
     * 汇总资源检索命中项。
     *
     * @param hits 命中列表
     * @param truncated 结果是否被截断
     * @param partial 是否仅返回了部分结果
     */
    @Schema(description = "资源检索的命中列表与结果完整性标记")
    public record Results(
            @Schema(description = "命中列表") List<Hit> hits,
            @Schema(description = "结果是否被截断") boolean truncated,
            @Schema(description = "是否仅返回了部分结果") boolean partial) {}
    /** 提供资源检索命中项的排序规则。 */
    public static Comparator<Hit> order(String term) {
        return Comparator.<Hit>comparingInt(hit -> {
            String name = hit.name().toLowerCase(Locale.ROOT);
            if (name.equals(term)) {
                return 0;
            }
            return name.startsWith(term) ? 1 : 2;
        }).thenComparing(Hit::name).thenComparing(Hit::namespace).thenComparing(Hit::kind);
    }
}
