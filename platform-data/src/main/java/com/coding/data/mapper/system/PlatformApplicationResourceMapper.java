package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformApplicationResource;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 应用资源台账（表 platform_application_resource）。 */
@Repository
public interface PlatformApplicationResourceMapper {

    int bindUid(@Param("appId") String appId, @Param("revision") int revision,
                @Param("kind") String kind, @Param("namespace") String namespace,
                @Param("name") String name, @Param("uid") String uid);

    int batchInsert(@Param("rows") List<PlatformApplicationResource> rows);

    List<PlatformApplicationResource> selectByRevision(@Param("appId") String appId,
                                                       @Param("revision") Integer revision);

    /** 台账中 fromRevision <= revision < toRevision 的行（上界不含）。 */
    List<PlatformApplicationResource> selectByRevisionRange(@Param("appId") String appId,
                                                            @Param("fromRevision") Integer fromRevision,
                                                            @Param("toRevision") Integer toRevision);

    /** 本应用历史上写过的所有对象（用于「对象已存在但不是我们的」冲突判定） */
    List<PlatformApplicationResource> selectByApp(@Param("appId") String appId);

    int deleteByAppRevision(@Param("appId") String appId, @Param("revision") Integer revision);
}
