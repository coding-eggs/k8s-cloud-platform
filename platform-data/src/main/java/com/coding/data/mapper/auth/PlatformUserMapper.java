package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformUser;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.time.LocalDateTime;
import java.util.List;

/** 通过 MyBatis 映射访问用户记录。 */
@Repository
public interface PlatformUserMapper {
    /**
     * 按主键删除用户。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(String id);

    /**
     * 写入一条用户。
     *
     * @param record 用户记录
     * @return 受影响的行数
     */
    int insert(PlatformUser record);

    /**
     * 仅写入用户中非空的字段。
     *
     * @param record 用户记录
     * @return 受影响的行数
     */
    int insertSelective(PlatformUser record);

    /**
     * 按主键查询用户。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformUser selectByPrimaryKey(String id);

    /**
     * 按主键更新用户中非空的字段。
     *
     * @param record 用户记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(PlatformUser record);

    /**
     * 按主键更新用户的映射字段。
     *
     * @param record 用户记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(PlatformUser record);

    /**
     * 按登录名查找未删除的用户。
     *
     * @param username 用户名
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformUser selectByUsername(String username);

    /**
     * 核对原密码存储值后更新初始密码。
     *
     * @param username 用户名
     * @param previous 预期的原密码存储值
     * @param encoded 新的密码存储值
     * @return 受影响的行数
     */
    int upgradeInitialPassword(@Param("username") String username, @Param("previous") String previous,
                               @Param("encoded") String encoded);

    /**
     * 管理员改资料：显示名 / 邮箱 / 状态（null 即写 null，用于清空；用户名不可改）
     *
     * @param id 用户标识
     * @param displayName 新的显示名，传入 {@code null} 时清空
     * @param email 新的邮箱地址，传入 {@code null} 时清空
     * @param status 写入的用户状态，1 表示启用
     * @return 更新资料的受影响行数，用户不存在或已删除时为 0
     */
    int updateProfile(@Param("id") String id, @Param("displayName") String displayName,
                      @Param("email") String email, @Param("status") Byte status);

    /**
     * 软删除：置 deleted_at 并禁用；用户名唯一索引仍占着（不可复用）
     *
     * @param id 用户标识
     * @return 本次标记为已删除并禁用的用户数
     */
    int softDelete(@Param("id") String id);

    /**
     * 全部未删除用户
     *
     * @return 所有未删除的用户，包含停用用户
     */
    List<PlatformUser> listAllActive();

    /**
     * 更新用户最近一次登录时间。
     *
     * @param id 记录 ID
     * @param dateTime 登录时间
     * @return 受影响的行数
     */
    int updateLastLoginTime(@Param("id") String id,@Param("dateTime") LocalDateTime dateTime);

    /**
     * 按 id 批量取（只取未删除的用户；调用方负责保证 ids 非空 —— `in ()` 是语法错误）
     *
     * @param ids 待查询的用户标识列表，不能为空
     * @return 匹配的未删除用户，包含停用用户
     */
    List<PlatformUser> selectByIds(@Param("ids") List<String> ids);
}
