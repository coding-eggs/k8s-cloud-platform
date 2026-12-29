package com.coding.platformapi.models;

import io.swagger.v3.oas.annotations.media.Schema;
import java.util.List;

/**
 * 一个功能的可用性旗标（租户侧投影）。
 * <p>⚠️ **有意不含版本与命名空间** —— 租户不需要知道 istiod 装在哪个命名空间，
 * 而"能少给就少给"是这条边界的默认立场（spec §5.2）。
 *
 * @param available 必要的服务仍有就绪副本，且该功能的其他前置条件满足
 * @param reason    人读的一句话（缺什么 / 探测不到），展示用
 * @param missing   缺的组件**展示名**列表（前端可据此高亮）
 * @param warning   仍可使用时的降级提示，不能当成禁用原因
 */
@Schema(description = "租户可见的功能可用性与组件依赖信息")
public record ComponentFlagDTO(
        @Schema(description = "必要的服务仍有就绪副本，且该功能的其他前置条件满足") boolean available,
        @Schema(description = "人读的一句话（缺什么 / 探测不到），展示用") String reason,
        @Schema(description = "缺的组件展示名列表（前端可据此高亮）") List<String> missing,
        @Schema(description = "仍可使用时的降级提示，不能当成禁用原因") String warning) {
    /**
     * 返回不带降级提示的功能状态。不可用原因和缺失组件仍由调用方提供。
     *
     * @param available 当前功能是否可用
     * @param reason 不可用原因
     * @param missing 缺失组件的展示名称
     */
    public ComponentFlagDTO(boolean available, String reason, List<String> missing) {
        this(available, reason, missing, null);
    }
}
