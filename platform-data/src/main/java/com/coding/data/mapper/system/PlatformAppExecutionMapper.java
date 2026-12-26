package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformAppExecution;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.Date;
import java.util.List;

/** 应用发布执行（表 platform_app_execution）。 */
@Repository
public interface PlatformAppExecutionMapper {

    /**
     * 被新发布取代：仅当仍是 INTERRUPTED 时置 FAILED。返回 0 表示状态已变（用户刚好点了继续）。
     *
     * @param id 被新发布取代的执行 ID
     * @param message 标记失败时写入的说明
     * @param finishedAt 执行结束时间
     * @return 更新的行数，仅仍处于 INTERRUPTED 状态的记录会被更新
     */
    int supersedeInterrupted(@Param("id") Long id, @Param("message") String message,
                             @Param("finishedAt") Date finishedAt);

    /**
     * 用户取消进行中的发布：仅 PENDING / RUNNING 可取消，置 INTERRUPTED 并清租约。
     * 返回 0 = 刚好结束或已被别人改过，调用方提示「状态已变化」。
     *
     * @param id 待取消的发布执行 ID
     * @param message 记录在执行上的取消说明
     * @return 转为 INTERRUPTED 的记录数
     */
    int cancel(@Param("id") Long id, @Param("message") String message);

    /**
     * 推进进度落库（取代直接 updateById）：只写仍是 PENDING / RUNNING 的行。
     * 被取消后，在途那一步的收尾写回 0 行，不会把取消覆盖回 RUNNING。
     *
     * @param id 发布执行 ID
     * @param status 要写入的执行状态
     * @param stage 当前阶段，传 {@code null} 时不更新
     * @param message 进度说明，传 {@code null} 时不更新
     * @param finishedAt 执行结束时间，传 {@code null} 时不更新
     * @return 更新的行数，执行已不处于 PENDING 或 RUNNING 时为 0
     */
    int updateProgress(@Param("id") Long id, @Param("status") String status, @Param("stage") String stage,
                       @Param("message") String message, @Param("finishedAt") Date finishedAt);


    /**
     * 查询全部活动执行（PENDING、RUNNING、INTERRUPTED）。
     *
     * @return 待执行、执行中或已中断的发布执行记录，按执行 ID 升序排列
     */
    List<PlatformAppExecution> selectActive();

    /**
     * 查询指定应用的活动执行（PENDING、RUNNING、INTERRUPTED）。
     *
     * @param appId 应用 ID
     * @return 该应用活动执行中 ID 最小的记录，无活动执行时为 {@code null}
     */
    PlatformAppExecution selectActiveByApp(@Param("appId") String appId);

    /**
     * 查询指定应用最近一次执行，包括已结束的执行。
     *
     * @param appId 应用 ID
     * @return 该应用 ID 最大的执行记录，未执行过时为 {@code null}
     */
    PlatformAppExecution selectLatestByApp(@Param("appId") String appId);

    /**
     * 写入一条发布执行记录。
     *
     * @param record 发布执行记录
     * @return 受影响的行数
     */
    int insert(PlatformAppExecution record);

    /**
     * 按 ID 更新发布执行记录。
     *
     * @param record 发布执行记录
     * @return 受影响的行数
     */
    int updateById(PlatformAppExecution record);

    /**
     * 抢租约并钉住归属：只有**上一拍就是本实例**、租约为空、或租约已过期时才成功。
     *
     * <p>归属必须在创建 / 继续时就写好（那时把租约也给出去）：否则别的实例会在「刚建好、
     * 还没人推进」的那几秒抢到一条本进程才持有凭据的执行，然后因为没凭据把它判成中断。
     *
     * <p>未取得租约时，当前实例跳过本轮推进。
     *
     * @param id 发布执行 ID
     * @param ownerId 请求持有租约的实例标识
     * @param now 判定原租约是否过期的时间
     * @param leaseUntil 领取成功后写入的租约到期时间
     * @return 更新的行数，状态不允许或其他实例仍持有有效租约时为 0
     */
    int claim(@Param("id") Long id, @Param("ownerId") String ownerId,
              @Param("now") Date now, @Param("leaseUntil") Date leaseUntil);

    /**
     * 停机交接：清掉本实例持有的活动执行的租约，别的实例下一拍就能接手，不必干等租约过期。
     * {@code excludeIds} 是停机时仍在跑的那几条 —— 它们的租约不能放，否则接手方会与这一步并发推进。
     * 只改 {@code owner_id = ownerId} 的行，不碰别的实例的。
     *
     * @param ownerId 准备交接的实例标识
     * @param excludeIds 需要保留租约的执行 ID，传 {@code null} 或空集合时不排除任何执行
     * @return 本实例名下符合条件的待执行或运行中记录的更新行数
     */
    int releaseLeases(@Param("ownerId") String ownerId, @Param("excludeIds") Collection<Long> excludeIds);

    /**
     * 按 ID 查询发布执行记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformAppExecution selectById(@Param("id") Long id);

    /**
     * 续跑：仅 FAILED / INTERRUPTED 可重开；清 finished_at / message。
     * started_at 重置为 startedAt，因为 HEALTH 超时按它计时，不重置的话中断久了一续跑就判超时。
     * 同一事务里把**归属和租约**一并写给续跑方：否则刚交接完就会被另一台抢走（连点「继续」的根因）。
     * 同一条语句里还要求它仍是该应用最新的执行（派生表绕开 MySQL 的 1093），否则返回 0。
     * 返回 0 表示状态已变（并发续跑）或已不是最新。
     *
     * @param id 待续跑的发布执行 ID
     * @param status 续跑起始状态
     * @param startedAt 重新计算执行超时的起始时间
     * @param ownerId 负责续跑的实例标识
     * @param leaseUntil 续跑实例的租约到期时间
     * @return 更新的行数，记录不再是该应用最新执行或状态不允许续跑时为 0
     */
    int reopen(@Param("id") Long id, @Param("status") String status, @Param("startedAt") Date startedAt,
               @Param("ownerId") String ownerId, @Param("leaseUntil") Date leaseUntil);
}
