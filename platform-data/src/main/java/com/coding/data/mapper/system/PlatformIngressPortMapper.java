package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformIngressPort;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 应用网关端口池分配（表 platform_ingress_port）。 */
@Repository
public interface PlatformIngressPortMapper {
    /** 某集群的全部行（含 RELEASED，冷却期判定要用） */
    List<PlatformIngressPort> selectByCluster(@Param("clusterId") String clusterId);

    /**
     * 查询应用服务当前占用的入口端口。
     *
     * @param appId 应用 ID
     * @param serviceKey 应用内的服务键
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformIngressPort selectActiveByService(@Param("appId") String appId, @Param("serviceKey") String serviceKey);

    /**
     * 查询指定集群和命名空间的有效端口分配。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @return 符合条件的记录列表
     */
    List<PlatformIngressPort> selectActiveByNamespace(@Param("clusterId") String clusterId,
                                                      @Param("namespace") String namespace);

    /**
     * 查询应用当前占用的入口端口。
     *
     * @param appId 应用 ID
     * @return 符合条件的记录列表
     */
    List<PlatformIngressPort> selectActiveByApp(@Param("appId") String appId);

    /** 端口被别人抢先时抛 DuplicateKeyException（uk_ingress_port） */
    int insert(PlatformIngressPort record);

    /**
     * 复用一条 RELEASED 行：条件 status=RELEASED 且 released_at &lt; cooldownCutoff；
     * 返回 0 = 期间被别人复用了（调用方换下一个端口）。
     */
    int reactivate(PlatformIngressPort record);

    /** 发布时更新协议，仅更新仍由该服务持有的端口。 */
    int updateProtocol(PlatformIngressPort record);

    /**
     * 释放应用服务持有的端口并记录释放时间。
     *
     * @param appId 应用 ID
     * @param serviceKey 应用内的服务键
     * @param now 当前时间
     * @return 受影响的行数
     */
    int releaseService(@Param("appId") String appId, @Param("serviceKey") String serviceKey, @Param("now") Date now);

    /**
     * 释放应用持有的入口端口并记录释放时间。
     *
     * @param appId 应用 ID
     * @param now 当前时间
     * @return 受影响的行数
     */
    int releaseApp(@Param("appId") String appId, @Param("now") Date now);
}
