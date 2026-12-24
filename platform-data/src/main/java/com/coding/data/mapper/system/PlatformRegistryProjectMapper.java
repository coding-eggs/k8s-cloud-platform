package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformRegistryProject;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 租户镜像项目台账（表 platform_registry_project）。 */
@Repository
public interface PlatformRegistryProjectMapper {

    /**
     * 写入一条镜像仓库项目。
     *
     * @param record 镜像仓库项目记录
     * @return 受影响的行数
     */
    int insert(PlatformRegistryProject record);

    /** 同步结果回写：host / project / credential / robot / status / message / last_synced_at */
    int updateResult(PlatformRegistryProject record);

    /**
     * 按 ID 查询镜像仓库项目。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRegistryProject selectById(@Param("id") String id);

    /**
     * 查询指定集群的镜像仓库项目。
     *
     * @param clusterId 集群 ID
     * @return 符合条件的记录列表
     */
    List<PlatformRegistryProject> selectByCluster(@Param("clusterId") String clusterId);

    /** tenantId 为 null 时匹配 tenant_id is null */
    PlatformRegistryProject selectByClusterAndTenant(@Param("clusterId") String clusterId,
                                                     @Param("tenantId") String tenantId);

    /**
     * 按集群和项目名查询镜像仓库项目。
     *
     * @param clusterId 集群 ID
     * @param projectName 镜像仓库项目名
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRegistryProject selectByClusterAndProject(@Param("clusterId") String clusterId,
                                                      @Param("projectName") String projectName);

    /**
     * 按关联凭据 ID 查询镜像仓库项目。
     *
     * @param credentialId 凭据 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRegistryProject selectByCredentialId(@Param("credentialId") String credentialId);

    /**
     * 查询指定租户关联的镜像仓库项目。
     *
     * @param tenantId 租户 ID
     * @return 符合条件的记录列表
     */
    List<PlatformRegistryProject> selectByTenant(@Param("tenantId") String tenantId);

    /** 凭据 → 项目名（流水线连接下拉展示用；量小，一次全取） */
    List<PlatformRegistryProject> selectAll();

    /**
     * 按 ID 删除镜像仓库项目。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") String id);
}
