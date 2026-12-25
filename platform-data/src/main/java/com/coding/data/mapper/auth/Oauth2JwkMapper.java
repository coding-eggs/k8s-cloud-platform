package com.coding.data.mapper.auth;

import com.coding.data.models.auth.Oauth2Jwk;
import org.springframework.stereotype.Repository;

import java.util.List;

/** 通过 MyBatis 映射访问 OAuth2 密钥记录。 */
@Repository
public interface Oauth2JwkMapper {
    /**
     * 按主键删除JWK 密钥记录。
     *
     * @param id 记录 ID
     * @return 受影响的行数
     */
    int deleteByPrimaryKey(Long id);

    /**
     * 写入一条JWK 密钥记录。
     *
     * @param record JWK 密钥记录
     * @return 受影响的行数
     */
    int insert(Oauth2Jwk record);

    /**
     * 仅写入JWK 密钥记录中非空的字段。
     *
     * @param record JWK 密钥记录
     * @return 受影响的行数
     */
    int insertSelective(Oauth2Jwk record);

    /**
     * 按主键查询JWK 密钥记录。
     *
     * @param id 记录 ID
     * @return 匹配的记录，未找到时为 {@code null}
     */
    Oauth2Jwk selectByPrimaryKey(Long id);

    /**
     * 按主键更新JWK 密钥记录中非空的字段。
     *
     * @param record JWK 密钥记录
     * @return 受影响的行数
     */
    int updateByPrimaryKeySelective(Oauth2Jwk record);

    /**
     * 按主键更新JWK 密钥记录的映射字段。
     *
     * @param record JWK 密钥记录
     * @return 受影响的行数
     */
    int updateByPrimaryKey(Oauth2Jwk record);

    /**
     * 查询已启用且在有效期内的密钥，优先级数值小的排在前面。
     *
     * @return 符合条件的记录列表
     */
    List<Oauth2Jwk> selectAll();

}