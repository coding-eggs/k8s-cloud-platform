package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppCopy;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

/** 通过 MyBatis 映射访问应用复制关系记录。 */
@Repository
public interface PlatformAppCopyMapper {
    /**
     * 按目标应用 ID 查询复制记录。
     *
     * @param targetAppId 目标应用 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppCopy selectByTarget(@Param("targetAppId") String targetAppId);

    /**
     * 按目标应用 ID 查询并锁定复制记录。
     *
     * @param targetAppId 目标应用 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppCopy selectByTargetForUpdate(@Param("targetAppId") String targetAppId);

    /**
     * 更新目标应用的待处理绑定信息。
     *
     * @param targetAppId 目标应用 ID
     * @param pendingJson 待处理绑定的 JSON 数据
     * @return 受影响的行数
     */
    int updatePending(@Param("targetAppId") String targetAppId, @Param("pendingJson") String pendingJson);

    /**
     * 按来源应用 ID 和请求 ID 查找复制记录。
     *
     * @param sourceAppId 来源应用 ID
     * @param requestId 复制请求 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppCopy selectByRequest(@Param("sourceAppId") String sourceAppId, @Param("requestId") String requestId);

    /**
     * 只锁目标命名空间分配。其他命名空间的复制可并行。
     *
     * @param tenantId 目标租户 ID
     * @param clusterId 目标集群 ID
     * @param namespace 目标命名空间名称
     * @return 被锁定的有效分配 ID，未匹配到启用租户和集群下的有效分配时返回 {@code null}
     */
    String lockTargetAllocation(@Param("tenantId") String tenantId, @Param("clusterId") String clusterId,
                                @Param("namespace") String namespace);

    /**
     * 写入一条应用复制记录。
     *
     * @param row 应用复制记录
     * @return 受影响的行数
     */
    int insert(PlatformAppCopy row);
}
