package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformPermission;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Collection;
import java.util.List;

/** 通过 MyBatis 映射访问平台权限记录。 */
@Repository
public interface PlatformPermissionMapper {
    /**
     * 按主键删除权限点。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(String id);

    /**
     * 写入一条权限点。
     *
     * @param record 权限点记录
     * @return 受影响的行数
     */
    int insert(PlatformPermission record);

    /**
     * 仅写入权限点中非空的字段。
     *
     * @param record 权限点记录
     * @return 受影响的行数
     */
    int insertSelective(PlatformPermission record);

    /**
     * 按主键查询权限点。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformPermission selectByPrimaryKey(String id);

    /**
     * 按主键更新权限点中非空的字段。
     *
     * @param record 权限点记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(PlatformPermission record);

    /**
     * 软删（deleted_at = now()）；仅对未删行生效。deleteByPrimaryKey 是硬删，管理面勿用。
     *
     * @param id 权限点记录主键
     * @return 软删除的记录数，记录不存在或已删除时为 0
     */
    int softDeleteById(String id);

    /**
     * 按主键更新权限点的映射字段。
     *
     * @param record 权限点记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(PlatformPermission record);

    /**
     * 查询有效的权限点。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformPermission> selectAllActive();

    /**
     * 查询指定服务的有效 API 权限点。
     *
     * @param service 服务标识
     * @return 符合条件的记录列表
     */
    List<PlatformPermission> selectActiveApiByService(@Param("service") String service);

    /**
     * 按 code 查询全部有效权限点行。
     * 注意：code 不再唯一（Task 4 起 ANY-of 语义，同一 code 可对应多个 URL 行），
     * 故返回列表而非单条；调用方须对该 code 的全部行一并处理。
     *
     * @param code 权限编码
     * @return 具有该编码且未删除的全部权限点记录
     */
    List<PlatformPermission> selectAllByCode(@Param("code") String code);

    /**
     * 按角色 ID 集合查询权限码。
     *
     * @param roleIds 角色 ID 集合
     * @return 角色对应的权限码
     */
    List<String> selectPermissionCodesByRoleIds(@Param("roleIds") Collection<String> roleIds);
}
