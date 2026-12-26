package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformApplicationReference;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 应用对平台对象的引用（表 platform_application_reference）。 */
@Repository
public interface PlatformApplicationReferenceMapper {

    /**
     * 写入一条应用引用关系。
     *
     * @param record 应用引用关系
     * @return 受影响的行数
     */
    int insert(PlatformApplicationReference record);

    /**
     * 删除指定应用的引用关系。
     *
     * @param appId 应用 ID
     * @return 受影响的行数
     */
    int deleteByApp(@Param("appId") String appId);

    /**
     * 移除应用对指定平台对象的引用，保留其他引用。
     *
     * @param appId 引用方应用 ID
     * @param refType 被引用的平台对象类型
     * @param refId 被引用的平台对象 ID
     * @return 删除的引用记录数
     */
    int deleteByAppAndRef(@Param("appId") String appId, @Param("refType") String refType,
                          @Param("refId") String refId);

    /**
     * 查询指定应用的应用引用关系。
     *
     * @param appId 应用 ID
     * @return 符合条件的记录列表
     */
    List<PlatformApplicationReference> selectByApp(@Param("appId") String appId);

    /**
     * 根据平台对象反查应用引用关系。
     *
     * @param refType 被引用的平台对象类型
     * @param refId 被引用的平台对象 ID
     * @return 指向该对象的应用引用记录
     */
    List<PlatformApplicationReference> selectByRef(@Param("refType") String refType,
                                                   @Param("refId") String refId);
}
