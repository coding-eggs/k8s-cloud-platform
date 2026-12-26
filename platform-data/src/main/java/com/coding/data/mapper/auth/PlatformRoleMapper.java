package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformRole;
import com.coding.data.models.system.SecurityRole;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问角色记录。 */
@Repository
public interface PlatformRoleMapper {
    /**
     * 按主键删除角色。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(String id);

    /**
     * 写入一条角色。
     *
     * @param record 角色记录
     * @return 受影响的行数
     */
    int insert(PlatformRole record);

    /**
     * 仅写入角色中非空的字段。
     *
     * @param record 角色记录
     * @return 受影响的行数
     */
    int insertSelective(PlatformRole record);

    /**
     * 按主键查询角色。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRole selectByPrimaryKey(String id);

    /**
     * 按主键更新角色中非空的字段。
     *
     * @param record 角色记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(PlatformRole record);

    /**
     * 按主键更新角色的映射字段。
     *
     * @param record 角色记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(PlatformRole record);

    /**
     * 查询用户关联的租户角色，排除已删除的角色和租户。
     *
     * @param userId 用户 ID
     * @return 符合条件的记录列表
     */
    List<SecurityRole> selectTenantRole(String userId);

    /**
     * 按编码查询角色。
     *
     * @param code 编码
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRole selectByCode(@Param("code") String code);

    /**
     * 全部未删除角色（配置页角色列表）
     *
     * @return 按角色作用域和编码排序的未删除角色，包含停用角色
     */
    List<PlatformRole> listAllActive();

    /**
     * 按 id 批量查未删除角色（用户平台角色回显 /user/platformRole/list）
     *
     * @param ids 待查询的角色标识列表，不能为空
     * @return 匹配的未删除角色，包含停用角色
     */
    List<PlatformRole> selectByIds(@Param("ids") List<String> ids);
}