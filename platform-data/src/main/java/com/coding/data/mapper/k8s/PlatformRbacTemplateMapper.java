package com.coding.data.mapper.k8s;

import com.coding.data.models.k8s.PlatformRbacTemplate;
import org.apache.ibatis.annotations.Param;
import org.springframework.stereotype.Repository;

import java.util.Date;
import java.util.List;

/** 通过 MyBatis 映射访问 RBAC 模板记录。 */
@Repository
public interface PlatformRbacTemplateMapper {

    /**
     * 写入一条RBAC 模板。
     *
     * @param record RBAC 模板记录
     * @return 受影响的行数
     */
    int insert(PlatformRbacTemplate record);

    /**
     * 按主键查询RBAC 模板。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRbacTemplate selectByPrimaryKey(@Param("id") String id);

    /**
     * 按名称查找RBAC 模板。
     *
     * @param name 名称
     * @return 匹配的记录，未找到时为 {@code null}
     */
    PlatformRbacTemplate selectByName(@Param("name") String name);

    /**
     * 查询RBAC 模板列表。
     *
     * @return 符合条件的记录列表
     */
    List<PlatformRbacTemplate> listAll();

    /**
     * 按主键更新RBAC 模板中非空的字段。
     *
     * @param record RBAC 模板记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(PlatformRbacTemplate record);

    /**
     * 软删除（置 deleted_at）
     *
     * @param id 角色模板标识
     * @param deletedAt 同时写入删除时间和更新时间的时刻
     * @return 软删除的模板记录数，模板不存在或已删除时为 0
     */
    int softDelete(@Param("id") String id, @Param("deletedAt") Date deletedAt);
}
