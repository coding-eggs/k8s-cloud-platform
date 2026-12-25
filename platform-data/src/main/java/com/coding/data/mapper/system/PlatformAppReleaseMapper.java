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

    /** 按发布号倒序 */
    List<PlatformAppRelease> selectByApp(@Param("appId") String appId);

    /** 没有发布时返回 null */
    Integer selectMaxNo(@Param("appId") String appId);

    /** 图上仅需要发布号和时间，不读取 manifest 或快照。 */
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

    /** 回填渲染结果，只写一次（manifest 为 null 或空白才写，已有值时不动），保持发布内容不可变。 */
    int updateRendered(@Param("id") Long id, @Param("manifest") String manifest,
                       @Param("objectsJson") String objectsJson);

    /** 发布说明随发布创建后即固定，后续只更新 status。 */
    int updateById(PlatformAppRelease record);
}
