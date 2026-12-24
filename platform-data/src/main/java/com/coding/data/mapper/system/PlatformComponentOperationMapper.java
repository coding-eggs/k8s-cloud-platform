package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformComponentOperation;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 组件安装/升级操作记录（S3.6）。只追加与更新状态，不删除。 */
@Repository
public interface PlatformComponentOperationMapper {

    /**
     * 写入一条组件操作记录。
     *
     * @param record 组件操作记录
     * @return 受影响的行数
     */
    int insert(PlatformComponentOperation record);

    /** 只更新可变的几个字段：status/message/log_tail/finished_at */
    int updateById(PlatformComponentOperation record);

    /**
     * 按主键查询组件操作记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformComponentOperation selectByPrimaryKey(@Param("id") Long id);

    /** 每个组件最近一次操作（含进行中的），组件 tab 首屏一次拿全 */
    List<PlatformComponentOperation> selectLatestPerComponent(@Param("clusterId") String clusterId);

    /**
     * 每个组件最近一次**成功**操作。编辑表单用它的 {@code values_snapshot.__platform}
     * 预填"当前生效"的告警回调地址 / Thanos Receive 地址。
     */
    List<PlatformComponentOperation> selectLatestSuccesses(@Param("clusterId") String clusterId);

    /**
     * 每个组件最近一次操作（**任何状态**）。
     *
     * <p>只用来给编辑表单预填「上次提交过的参数」—— 装失败后表单不应该全变默认值。
     * <b>不能</b>拿它判断「已装版本 / 升级基线」，那两件事只看成功记录。
     */
    List<PlatformComponentOperation> selectLatestAttempts(@Param("clusterId") String clusterId);

    /**
     * 某组件最近一次操作（**任何状态**）。
     *
     * <p>没有成功记录时当「上次提交的参数」兜底用：前端「没改动就不下发」的字段要靠它补回来。
     */
    PlatformComponentOperation selectLatestAttempt(@Param("clusterId") String clusterId,
                                                   @Param("componentCode") String componentCode);

    /** 最近一次成功的操作（升级时用它取 fromVersion） */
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

    /** 该组件是否有过任何操作记录（含失败/中断）：用来区分「平台装过但没成功」和「手工装的」 */
    int countAttempted(@Param("clusterId") String clusterId, @Param("componentCode") String componentCode);

    /**
     * 查询超过指定分钟数仍处于待执行或运行状态的组件操作。
     *
     * @param minutes 超时阈值，单位为分钟
     * @return 符合条件的记录列表
     */
    List<PlatformComponentOperation> selectStaleRunning(@Param("minutes") int minutes);
}
