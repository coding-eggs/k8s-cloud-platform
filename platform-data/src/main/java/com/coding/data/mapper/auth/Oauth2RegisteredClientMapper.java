package com.coding.data.mapper.auth;

import com.coding.data.models.auth.Oauth2RegisteredClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问 OAuth2 客户端注册记录。 */
@Repository
public interface Oauth2RegisteredClientMapper {
    /**
     * 按主键删除OAuth2 客户端注册记录。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(String id);

    /**
     * 写入一条OAuth2 客户端注册记录。
     *
     * @param record OAuth2 客户端注册记录
     * @return 受影响的行数
     */
    int insert(Oauth2RegisteredClient record);

    /**
     * 仅写入OAuth2 客户端注册记录中非空的字段。
     *
     * @param record OAuth2 客户端注册记录
     * @return 受影响的行数
     */
    int insertSelective(Oauth2RegisteredClient record);

    /**
     * 按主键查询OAuth2 客户端注册记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    Oauth2RegisteredClient selectByPrimaryKey(String id);

    /**
     * 列出已注册的 OAuth2 客户端。
     *
     * @return 符合条件的记录列表
     */
    List<Oauth2RegisteredClient> selectList();

    /**
     * 按主键更新OAuth2 客户端注册记录中非空的字段。
     *
     * @param record OAuth2 客户端注册记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(Oauth2RegisteredClient record);

    /**
     * 按主键更新OAuth2 客户端注册记录的映射字段。
     *
     * @param record OAuth2 客户端注册记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(Oauth2RegisteredClient record);
}