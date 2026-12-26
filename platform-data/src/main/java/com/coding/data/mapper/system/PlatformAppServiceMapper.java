package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppService;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Set;

/** 应用的服务（表 platform_app_service）。 */
@Repository
public interface PlatformAppServiceMapper {

    /**
     * 用于核对工作负载名称占用的服务及快照信息。
     *
     * @param slug 工作负载短名
     * @param serviceKey 服务键
     * @param snapshotJson 应用快照 JSON
     * @param objectName 资源对象名称
     */
    record WorkloadClaim(String slug, String serviceKey, String snapshotJson, String objectName) {}

    /**
     * 按集群和命名空间锁定分配记录。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @return 被锁定的分配 ID
     */
    String lockNamespace(@Param("clusterId") String clusterId, @Param("namespace") String namespace);

    /**
     * 查询同一空间内其他应用对工作负载名称的占用情况。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @param appId 应用 ID
     * @param slug 应用短名
     * @param objectNames 工作负载对象名称集合
     * @return 符合条件的记录列表
     */
    List<WorkloadClaim> listWorkloadClaims(@Param("clusterId") String clusterId, @Param("namespace") String namespace,
                                           @Param("appId") String appId, @Param("slug") String slug,
                                           @Param("objectNames") Set<String> objectNames);

    /**
     * 查询指定应用的应用服务。
     *
     * @param appId 应用 ID
     * @return 符合条件的记录列表
     */
    List<PlatformAppService> selectByApp(@Param("appId") String appId);

    /**
     * 查询并锁定指定应用的应用服务。
     *
     * @param appId 应用 ID
     * @return 符合条件的记录列表
     */
    List<PlatformAppService> selectByAppForUpdate(@Param("appId") String appId);

    /**
     * 按应用 ID 和业务键查询应用服务。
     *
     * @param appId 应用 ID
     * @param serviceKey 应用内的服务键
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppService selectByKey(@Param("appId") String appId, @Param("serviceKey") String serviceKey);

    /**
     * 同集群（未删除应用）里期望配置写了 nodePort 的服务行：给 NodePort 分配避让还没发布的端口。
     *
     * @param clusterId 目标集群 ID
     * @return 未删除应用中期望配置含 {@code "nodePort"} 的服务记录
     */
    List<PlatformAppService> selectNodePortServicesInCluster(@Param("clusterId") String clusterId);

    /**
     * 写入一条应用服务。
     *
     * @param record 应用服务记录
     * @return 受影响的行数
     */
    int insert(PlatformAppService record);

    /**
     * 按 ID 和版本号更新应用服务的期望配置及待删除标记。
     *
     * @param record 包含服务 ID、期望版本和更新时间的记录，期望配置和待删除标记仅在非空时更新
     * @return 更新并递增版本号的行数，记录不存在或版本不匹配时为 0
     */
    int updateWithVersion(PlatformAppService record);

    /**
     * 按 ID 删除应用服务。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") Long id);
}
