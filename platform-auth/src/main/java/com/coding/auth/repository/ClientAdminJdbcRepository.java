package com.coding.auth.repository;

import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;

/**
 * 补充 Spring Authorization Server 注册客户端仓库未提供的列表和删除操作。
 * 沿用授权服务的 JDBC 数据源，客户端对象仍由框架仓库读取和保存。
 */
@Repository
@RequiredArgsConstructor
public class ClientAdminJdbcRepository {

    private final JdbcTemplate jdbcTemplate;

    /**
     * 查询管理端可见的全部注册记录，包括停用的客户端。
     *
     * @return 按客户端标识签发时间升序排列的注册记录主键
     */
    public List<String> listIds() {
        return jdbcTemplate.queryForList(
                "SELECT id FROM oauth2_registered_client ORDER BY client_id_issued_at", String.class);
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
