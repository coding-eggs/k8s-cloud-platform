package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformComponentOperation;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 组件操作记录。只追加与更新状态，不删除。 */
@Repository
public interface PlatformComponentOperationMapper {

    /**
     * 仅供卸载保护检查，禁止把配置原文带到响应或日志中。
     *
     * @param source 平台配置来源，区分应用设置、服务草稿与中间件实例
     * @param namespace 业务资源所在命名空间
     * @param name 用于提示管理员定位使用者的名称
     * @param configuration 当前保存的 JSON 配置
     */
    record ConsumerConfig(String source, String namespace, String name, String configuration) {}

    /**
     * 平台管理员卸载前按目标集群跨租户检查当前配置，包括尚未发布的草稿。
     *
     * @param clusterId 卸载目标集群
     * @param tracing 为真时检查应用级追踪设置，为假时检查中间件存储或监控
     * @return 目标集群所有未删除应用的服务和本次相关的配置
     */
    List<ConsumerConfig> selectComponentConsumers(@Param("clusterId") String clusterId,
                                                 @Param("tracing") boolean tracing);

    /**
     * 仅供平台管理员卸载预检，查询指定集群中任一租户的流水线画布或在途运行。
     *
     * @param clusterId 卸载目标集群
     * @return 首条阻断项的类型、命名空间和名称，未占用时为空
     */
    String selectTektonConsumer(@Param("clusterId") String clusterId);

    /**
     * 写入一条组件操作记录。
     *
     * @param record 组件操作记录
     * @return 受影响的行数
     */
    int insert(PlatformComponentOperation record);

    /**
     * 按 ID 和允许的前置状态推进组件操作，已结束的操作不能重新写入。
     *
     * @param record 包含操作 ID 及待更新字段的记录，仅写入非空的状态、消息、日志尾部和结束时间
     * @return 更新成功为 1，记录不存在或已不符合前置状态为 0
     */
    int updateById(PlatformComponentOperation record);

    /**
     * 按主键查询组件操作记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformComponentOperation selectByPrimaryKey(@Param("id") Long id);

    /**
     * 每个组件最近一次操作（含进行中的），组件 tab 首屏一次拿全
     *
     * @param clusterId 目标集群 ID
     * @return 每个组件 ID 最大的操作记录，按组件编码排序，包含进行中和 REUSE 操作
     */
    List<PlatformComponentOperation> selectLatestPerComponent(@Param("clusterId") String clusterId);

    /**
     * 每个组件最近一次成功操作，包含成功卸载。读取生效配置时需判断动作。
     *
     * @param clusterId 目标集群 ID
     * @return 各组件排除 REUSE 后 ID 最大的成功记录，按组件编码排序
     */
    List<PlatformComponentOperation> selectLatestSuccesses(@Param("clusterId") String clusterId);

    /**
     * 每个组件最近一次成功卸载之后的安装、升级或编辑尝试（含取消）。
     *
     * <p>只用来给编辑表单预填「上次提交过的参数」—— 装失败后表单不应该全变默认值。
     * <b>不能</b>拿它判断「已装版本 / 升级基线」，那两件事只看成功记录。
     *
     * @param clusterId 目标集群 ID
     * @return 各组件当前安装周期内 ID 最大的尝试，按组件编码排序
     */
    List<PlatformComponentOperation> selectLatestAttempts(@Param("clusterId") String clusterId);

    /**
     * 某组件最近一次成功卸载之后的安装、升级或编辑尝试（含取消）。
     *
     * <p>没有成功记录时当「上次提交的参数」兜底用：前端「没改动就不下发」的字段要靠它补回来。
     *
     * @param clusterId 目标集群 ID
     * @param componentCode 组件编码
     * @return 当前安装周期内 ID 最大的尝试，未找到时为 {@code null}
     */
    PlatformComponentOperation selectLatestAttempt(@Param("clusterId") String clusterId,
                                                   @Param("componentCode") String componentCode);

    /**
     * 最近一次成功的操作，包含成功卸载，保留历史展示所需的原始动作。
     *
     * @param clusterId 目标集群 ID
     * @param componentCode 组件编码
     * @return 排除 REUSE 后 ID 最大的成功记录，未找到时为 {@code null}
     */
    PlatformComponentOperation selectLatestSuccess(@Param("clusterId") String clusterId,
                                                   @Param("componentCode") String componentCode);

    /**
     * 统计指定集群和组件正在进行的操作。
     *
     * @param clusterId 集群 ID
     * @param componentCode 组件编码
     * @return 待执行和运行中的操作总数
     */
    int countRunning(@Param("clusterId") String clusterId, @Param("componentCode") String componentCode);

    /**
     * 统计组件操作尝试次数，用于区分平台操作失败与手工安装。
     *
     * @param clusterId 目标集群 ID
     * @param componentCode 组件编码
     * @return 当前安装周期内成功、失败或结果未知的安装、升级和编辑次数，不含取消或在途操作
     */
    int countAttempted(@Param("clusterId") String clusterId, @Param("componentCode") String componentCode);

    /**
     * 查询超过指定分钟数仍处于待执行或运行状态的组件操作。
     *
     * @param minutes 超时阈值，单位为分钟
     * @return 符合条件的记录列表
     */
    List<PlatformComponentOperation> selectStaleRunning(@Param("minutes") int minutes);
}
