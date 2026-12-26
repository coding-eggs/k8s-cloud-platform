package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformApplicationResource;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 应用资源台账（表 platform_application_resource）。 */
@Repository
public interface PlatformApplicationResourceMapper {

    /**
     * 为指定应用版本下的资源记录绑定实际对象 UID。
     *
     * @param appId 应用 ID
     * @param revision 版本号
     * @param kind 类型
     * @param namespace 命名空间
     * @param name 名称
     * @param uid Kubernetes 对象 UID
     * @return 受影响的行数
     */
    int bindUid(@Param("appId") String appId, @Param("revision") int revision,
                @Param("kind") String kind, @Param("namespace") String namespace,
                @Param("name") String name, @Param("uid") String uid);

    /**
     * 批量记录应用资源。
     *
     * @param rows 资源记录集合
     * @return 受影响的行数
     */
    int batchInsert(@Param("rows") List<PlatformApplicationResource> rows);

    /**
     * 查询应用指定版本的资源清单。
     *
     * @param appId 应用 ID
     * @param revision 版本号
     * @return 符合条件的记录列表
     */
    List<PlatformApplicationResource> selectByRevision(@Param("appId") String appId,
                                                       @Param("revision") Integer revision);

    /**
     * 按左闭右开的版本区间查询应用资源台账。
     *
     * @param appId 应用 ID
     * @param fromRevision 起始版本号（含）
     * @param toRevision 结束版本号（不含）
     * @return 指定版本区间内该应用的资源台账记录
     */
    List<PlatformApplicationResource> selectByRevisionRange(@Param("appId") String appId,
                                                            @Param("fromRevision") Integer fromRevision,
                                                            @Param("toRevision") Integer toRevision);

    /**
     * 查询应用历史上写过的所有资源，用于判断已存在对象的归属。
     *
     * @param appId 应用 ID
     * @return 该应用所有版本的资源台账记录
     */
    List<PlatformApplicationResource> selectByApp(@Param("appId") String appId);

    /**
     * 删除应用指定版本的资源记录。
     *
     * @param appId 应用 ID
     * @param revision 版本号
     * @return 受影响的行数
     */
    int deleteByAppRevision(@Param("appId") String appId, @Param("revision") Integer revision);
}
