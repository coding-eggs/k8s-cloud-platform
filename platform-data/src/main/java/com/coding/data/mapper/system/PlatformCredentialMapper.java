package com.coding.data.mapper.system;

import com.coding.data.models.system.PlatformCredential;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/**
 * 凭据读写。设计见 docs/development/image-registry.md §9.1。
 *
 * <p><b>{@link #update} 与 {@link #updateVerifyResult} 分开</b>：前者写用户可改的列，
 * 后者只写测试结果两列。合成一个「整体更新」会让「保存」与「测试」互相覆盖 ——
 * 用户在测试结果落库前保存了表单，就会把上次的验证时间抹掉。
 */
@Repository
public interface PlatformCredentialMapper {

    /**
     * 写入一条凭据。
     *
     * @param c 凭据记录
     * @return 受影响的行数
     */
    int insert(PlatformCredential c);

    /**
     * 按 ID 更新凭据配置和归属信息，保留上次验证时间与验证错误。
     *
     * @param c 包含凭据 ID、配置、租户归属及来源的凭据记录
     * @return 更新的凭据记录数
     */
    int update(PlatformCredential c);

    /**
     * 按 ID 删除凭据。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteById(@Param("id") String id);

    /**
     * 按 ID 查询凭据。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformCredential selectById(@Param("id") String id);

    /**
     * 按名称查找凭据。
     *
     * @param name 名称
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformCredential selectByName(@Param("name") String name);

    /**
     * 查询凭据列表。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformCredential> selectAll();

    /**
     * 该租户**启用的 registry 凭据**（{@code HARBOR} / {@code DOCKERHUB}）。
     *
     * <p>用途：拼命名空间的默认拉取凭据。
     * {@code GIT} 与停用的行不算 —— 它们不是拉镜像用的。
     *
     * @param tenantId 凭据所属租户 ID
     * @return 已启用的 Harbor 和 Docker Hub 凭据，按创建时间、ID 升序排列
     */
    List<PlatformCredential> listEnabledRegistryByTenant(@Param("tenantId") String tenantId);

    /**
     * 验证成功时更新验证时间并清空错误信息，失败时仅写入错误信息。
     *
     * @param id 凭据 ID
     * @param ok 本次验证是否成功
     * @param error 验证失败时写入的错误信息
     * @param at 验证成功时写入的验证时间
     * @return 更新验证结果的记录数
     */
    int updateVerifyResult(@Param("id") String id,
                           @Param("ok") boolean ok,
                           @Param("error") String error,
                           @Param("at") Date at);

    /**
     * 按租户启用状态同步指定名称的 Harbor 凭据。
     *
     * @param tenantId 租户 ID
     * @param name 名称
     * @return 受影响的行数
     */
    int syncManagedProjectStatus(@Param("tenantId") String tenantId, @Param("name") String name);

    /**
     * 按租户和名称删除托管的 Harbor 凭据。
     *
     * @param tenantId 租户 ID
     * @param name 名称
     * @return 受影响的行数
     */
    int deleteManagedProjectCredential(@Param("tenantId") String tenantId, @Param("name") String name);

    /**
     * 使未关联项目的托管 Harbor 凭据与未删除租户的启用状态保持一致。
     *
     * @param tenantId 需要同步启用状态的租户 ID
     * @return 按租户状态更新的未关联 Harbor 凭据数，租户存在尚未绑定凭据的项目时不更新
     */
    int syncUnlinkedHarborCredentialStatus(@Param("tenantId") String tenantId);

    /**
     * 删除该租户已失去项目关联的 Harbor 凭据。
     *
     * @param tenantId 租户 ID
     * @return 受影响的行数
     */
    int deleteUnlinkedHarborCredentials(@Param("tenantId") String tenantId);
}
