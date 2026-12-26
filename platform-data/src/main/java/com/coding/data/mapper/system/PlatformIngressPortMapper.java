package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformIngressPort;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 应用网关端口池分配（表 platform_ingress_port）。 */
@Repository
public interface PlatformIngressPortMapper {
    /**
     * 查询集群的端口分配及释放记录，供判断端口是否已过冷却期。
     *
     * @param clusterId 目标集群 ID
     * @return 按端口号升序排列的全部分配记录，含已释放的端口
     */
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

    /**
     * 分配入口端口。发生唯一键冲突时，调用方捕获 {@code DuplicateKeyException}，检查当前服务是否已有分配。
     *
     * @param record 待分配的集群端口及归属信息，插入后回填生成的 ID
     * @return 新增的活动端口分配记录数
     */
    int insert(PlatformIngressPort record);

    /**
     * 复用释放时间早于指定截止时间的 RELEASED 记录。原服务申请收回端口时，可由调用方调整截止时间跳过冷却期。
     *
     * @param record 包含已释放记录 ID、冷却截止时间及新归属和协议的端口分配信息
     * @return 重新启用的记录数，记录已被复用或释放时间未早于截止时间时为 0
     */
    int reactivate(PlatformIngressPort record);

    /**
     * 发布时更新协议，仅更新仍由该服务持有的端口。
     *
     * @param record 包含端口记录 ID、集群、命名空间、应用、服务键及新协议和更新时间的记录
     * @return 更新的行数，端口已释放或归属不匹配时为 0
     */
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
