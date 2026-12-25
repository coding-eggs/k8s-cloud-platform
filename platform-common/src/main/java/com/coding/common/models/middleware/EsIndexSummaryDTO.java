package com.coding.common.models.middleware;

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

/**
 * Elasticsearch 的一个索引（`_cat/indices` 的行）。
 *
 * <p>只做**只读**展示：平台不改索引、不删索引 —— 那些操作要求平台理解用户的 mapping 与生命周期
 * （ILM / 数据流），不属于纳管范围。
 */
@Schema(description = "Elasticsearch 索引摘要")
@Data
public class EsIndexSummaryDTO {

    @Schema(description = "索引名称")
    private String name;

    /** green / yellow / red */
    @Schema(description = "健康状态（green / yellow / red）")
    private String health;

    /** open / close */
    @Schema(description = "状态（open / close）")
    private String status;

    @Schema(description = "主分片信息")
    private Integer primaries;

    @Schema(description = "副本数")
    private Integer replicas;

    /** 文档数；关闭的索引读不到，为 null */
    @Schema(description = "文档数；关闭的索引读不到，为 null")
    private Long docs;

    /** 人类可读的存储占用（`_cat` 的原始写法，如 {@code 6.7mb}） */
    @Schema(description = "人类可读的存储占用（_cat 的原始写法，如 6.7mb）")
    private String storeSize;

    /** 创建时间（`creation.date.string`，本地化字符串） */
    @Schema(description = "创建时间（creation.date.string，本地化字符串）")
    private String createdAt;
}
