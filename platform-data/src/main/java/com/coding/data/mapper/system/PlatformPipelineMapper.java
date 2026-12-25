package com.coding.data.mapper.system;

import java.util.Collection;
import com.coding.data.models.auth.PlatformTenantNamespace;
import com.coding.data.models.system.StatusCount;
import com.coding.data.models.system.PlatformPipeline;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 流水线定义的读写（表 {@code platform_pipeline}）。
 *
 * <p><b>查询一律带 clusterId + namespace</b>：流水线是命名空间级资源，没有「列出全部集群的流水线」
 * 这个动作（与 Deployment 一样）。租户边界靠这两个字段 + 分配表，不靠这张表里的租户列。
 */
@Repository
public interface PlatformPipelineMapper {

    /**
     * 写入一条流水线。
     *
     * @param p 流水线记录
     * @return 受影响的行数
     */
    int insert(PlatformPipeline p);

    /**
     * 更新流水线配置。
     *
     * @param p 流水线记录
     * @return 受影响的行数
     */
    int update(PlatformPipeline p);

    /**
     * 按 ID 删除流水线。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") String id);

    /**
     * 按 ID 查询流水线。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformPipeline selectById(@Param("id") String id);

    /** 唯一索引 uk_pipeline 的那三列 —— 建/改时判重也用它 */
    PlatformPipeline selectByKey(@Param("clusterId") String clusterId,
                                 @Param("namespace") String namespace,
                                 @Param("name") String name);

    /**
     * 查询指定集群和命名空间的流水线。
     *
     * @param clusterId 集群 ID
     * @param namespace 命名空间
     * @return 符合条件的记录列表
     */
    List<PlatformPipeline> listByNamespace(@Param("clusterId") String clusterId,
                                           @Param("namespace") String namespace);

    /**
     * 租户级列表：按「集群 + 命名空间」对查（租户边界由分配表决定，本表没有 tenant_id）。
     *
     * <p>⚠️ **不能只按命名空间名查**：不同集群可以有同名命名空间，按名字查会把别的集群的流水线带出来。
     */
    List<PlatformPipeline> listByPairs(@Param("pairs") List<PlatformTenantNamespace> pairs);

    /** 平台侧（无租户帽、未指定位置）看全部 */
    List<PlatformPipeline> listAll();

    /**
     * 流水线运行和等待状态统计。
     *
     * @param id 流水线标识
     * @param runningCount 运行中数量
     * @param waitingDeployCount 等待部署数量
     * @param deployingCount 部署中数量
     * @param activeRunName 仅有一条活跃运行时返回的运行名称
     */
    record Activity(String id, long runningCount, long waitingDeployCount, long deployingCount, String activeRunName) {}

    /** 只读活跃运行的聚合。位置对为 null 表示平台全量，空集合无结果。 */
    List<Activity> listActivity(@Param("pairs") List<PlatformTenantNamespace> pairs);

    /**
     * 流水线最近构建关联的源码及画布信息。
     *
     * @param id 流水线标识
     * @param sourceJson 源码信息 JSON
     * @param canvasJson 画布 JSON
     * @param maskedNodesJson 被屏蔽节点的 JSON
     */
    record LatestBuild(String id, String sourceJson, String canvasJson, String maskedNodesJson) {}

    /** 按已校验可见的流水线 ID 批量查最近一次运行，不限运行状态。没有运行记录的流水线不返回。 */
    List<LatestBuild> listLatestBuilds(@Param("ids") List<String> ids);

    /** 概览计数；clusterId 为 null = 全部集群，namespaces 为 null = 不限、空集合 = 无结果 */
    List<StatusCount> countLatestRunStatus(@Param("clusterId") String clusterId,
                                           @Param("namespaces") Collection<String> namespaces);
}
