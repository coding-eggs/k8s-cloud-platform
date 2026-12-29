package com.coding.auth.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.oauth2.server.authorization.client.JdbcRegisteredClientRepository.JsonMapperRegisteredClientRowMapper;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClient;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 补充 Spring Authorization Server 注册客户端仓库未提供的列表和删除操作。
 * 沿用授权服务的 JDBC 数据源和框架默认的客户端行映射器。
 */
@Repository
@RequiredArgsConstructor
public class ClientAdminJdbcRepository {

    private final JdbcTemplate jdbcTemplate;
    private final RowMapper<RegisteredClient> rowMapper = new JsonMapperRegisteredClientRowMapper();

    /**
     * 一次读取管理端可见的全部注册记录，包括停用的客户端。
     *
     * @return 按客户端标识签发时间升序排列的注册客户端
     */
    public List<RegisteredClient> listAll() {
        // 与框架的单条查询使用相同字段，由行映射器还原认证方式、授权范围和令牌设置。
        return jdbcTemplate.query("""
                SELECT id, client_id, client_id_issued_at, client_secret, client_secret_expires_at,
                       client_name, client_authentication_methods, authorization_grant_types,
                       redirect_uris, post_logout_redirect_uris, scopes, client_settings, token_settings
                FROM oauth2_registered_client
                ORDER BY client_id_issued_at
                """, rowMapper);
    }

    /**
     * 先清理该客户端的授权同意记录，再删除注册记录。调用方负责校验内置客户端保护规则。
     *
     * @param id 注册记录主键，对应授权同意表的 registered_client_id
     */
    public void deleteById(String id) {
        jdbcTemplate.update("DELETE FROM oauth2_authorization_consent WHERE registered_client_id = ?", id);
        jdbcTemplate.update("DELETE FROM oauth2_registered_client WHERE id = ?", id);
    }
}
