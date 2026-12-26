package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppRelease;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 应用发布（表 platform_app_release）。 */
@Repository
public interface PlatformAppReleaseMapper {

    /**
     * 按应用 ID 和发布号查找发布记录。
     *
     * @param appId 应用 ID
     * @param releaseNo 发布号
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppRelease selectByNo(@Param("appId") String appId, @Param("releaseNo") Integer releaseNo);

    /**
     * 查询应用的发布历史。
     *
     * @param appId 应用 ID
     * @return 按发布号降序排列的发布记录
     */
    List<PlatformAppRelease> selectByApp(@Param("appId") String appId);

    /**
     * 查询应用当前的最大发布号。
     *
     * @param appId 应用 ID
     * @return 该应用的最大发布号，没有发布记录时为 {@code null}
     */
    Integer selectMaxNo(@Param("appId") String appId);

    /**
     * 图上仅需要发布号和时间，不读取 manifest 或快照。
     *
     * @param appId 应用 ID
     * @param start 发布创建时间下界（含）
     * @param end 发布创建时间上界（含）
     * @return 按创建时间升序排列的发布标记，仅包含发布号和创建时间
     */
    List<PlatformAppRelease> monitorMarkers(@Param("appId") String appId, @Param("start") Date start,
                                           @Param("end") Date end);

    /**
     * 按应用 ID 和晋级键查找关联的执行 ID。
     *
     * @param appId 应用 ID
     * @param promotionKey 晋级键
     * @return 晋级对应的执行 ID
     */
    Long selectPromotionExecution(@Param("appId") String appId, @Param("promotionKey") String promotionKey);

    /**
     * 写入一条应用发布记录。
     *
     * @param record 应用发布记录
     * @return 受影响的行数
     */
    int insert(PlatformAppRelease record);

    /**
     * 回填渲染结果，只写一次（manifest 为 null 或空白才写，已有值时不动），保持发布内容不可变。
     *
     * @param id 发布记录 ID
     * @param manifest 渲染生成的资源清单
     * @param objectsJson 渲染生成的资源对象列表 JSON
     * @return 回填的行数，记录不存在或已有非空白清单时为 0
     */
    int updateRendered(@Param("id") Long id, @Param("manifest") String manifest,
                       @Param("objectsJson") String objectsJson);

    /**
     * 发布说明随发布创建后即固定，后续只更新 status。
     *
     * @param record 包含发布记录 ID 和新状态的记录
     * @return 更新发布状态的行数
     */
    int updateById(PlatformAppRelease record);
}
