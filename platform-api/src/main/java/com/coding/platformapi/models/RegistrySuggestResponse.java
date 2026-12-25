package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;

import java.util.List;

/**
 * 补全结果。
 *
 * <p>每条都带**来源连接名**：一次输入会同时问多条连接（聚合，见
 * docs/development/image-registry.md §9.2），
 * 而「这条候选是哪个仓库来的」是唯一无法从候选串里推出来的信息
 * （Harbor 档的候选串自带 host，但「是哪个连接」推不出来）。
 *
 * @param items 镜像补全候选项
 */
@Schema(description = "镜像候选值")
public record RegistrySuggestResponse(
        @Schema(description = "镜像补全候选项") List<Item> items) {

    /**
     * @param value          要填进输入框的**完整字符串**，前端整段替换、不做任何拼接
     * @param connectionName 来源连接名，**只用于展示**。⚠️ 它**不是唯一键** ——
     *                       {@code platform_credential.name} 上有唯一约束，但前端不该依赖它做后续查询，
     *                       也不该只用它当 {@code v-for} 的 key（两条连接返回同一个 value 是可能的）
     * @param digest 镜像摘要
     */
    @Schema(name = "RegistrySuggestItem", description = "镜像补全候选值及其来源连接与摘要")
    public record Item(
            @Schema(description = "要填进输入框的完整字符串，前端整段替换、不做任何拼接") String value,
            @Schema(description = "来源连接名，只用于展示") String connectionName,
            @Schema(description = "镜像摘要") String digest) {
        /** 从镜像引用中分离仓库地址和版本信息。 */
        public static Item fromReference(String reference, String connectionName) {
            int at = reference.indexOf('@');
            return at < 0 ? new Item(reference, connectionName, null)
                    : new Item(reference.substring(0, at), connectionName, reference.substring(at + 1));
        }
    }
}
