package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppRelease;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 应用发布（表 platform_app_release）。 */
@Repository
public interface PlatformAppReleaseMapper {

    PlatformAppRelease selectByNo(@Param("appId") String appId, @Param("releaseNo") Integer releaseNo);

    /** 按发布号倒序 */
    List<PlatformAppRelease> selectByApp(@Param("appId") String appId);

    /** 没有发布时返回 null */
    Integer selectMaxNo(@Param("appId") String appId);

    /** 图上仅需要发布号和时间，不读取 manifest 或快照。 */
    @org.apache.ibatis.annotations.Select("SELECT release_no AS releaseNo, created_at AS createdAt FROM platform_app_release WHERE app_id=#{appId} AND created_at BETWEEN #{start} AND #{end} ORDER BY created_at")
    List<PlatformAppRelease> monitorMarkers(@Param("appId") String appId, @Param("start") java.util.Date start,
                                           @Param("end") java.util.Date end);

    Long selectPromotionExecution(@Param("appId") String appId, @Param("promotionKey") String promotionKey);

    int insert(PlatformAppRelease record);

    /** 回填渲染结果，只写一次（manifest 为 null 或空白才写，已有值时不动），保持发布内容不可变。 */
    int updateRendered(@Param("id") Long id, @Param("manifest") String manifest,
                       @Param("objectsJson") String objectsJson);

    /** 发布说明随发布创建后即固定，后续只更新 status。 */
    int updateById(PlatformAppRelease record);
}
