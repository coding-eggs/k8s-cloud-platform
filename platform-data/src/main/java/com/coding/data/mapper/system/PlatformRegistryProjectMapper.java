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

    /**
     * 按记录 ID 回写镜像项目的仓库地址、项目名、凭据、机器人账号、同步状态、消息及时间。
     *
     * @param record 携带项目记录 ID 及本次同步结果的台账记录
     * @return 受影响的项目行数
     */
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

    /**
     * 按集群与租户查询镜像仓库项目。
     *
     * @param clusterId 集群 ID
     * @param tenantId 租户 ID，为 {@code null} 时只匹配租户列为空的项目
     * @return 匹配的项目记录，未找到时为 {@code null}
     */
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

    /**
     * 查询全部镜像仓库项目，供流水线连接下拉框按凭据显示项目名。
     *
     * @return 跨集群、跨租户的镜像项目台账记录
     */
    List<PlatformRegistryProject> selectAll();

    /**
     * 按 ID 删除镜像仓库项目。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") String id);
}
