package com.coding.data.mapper.auth;

import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证租户成员查询中平台管理员的豁免条件。 */
class PlatformUserTenantMapperXmlTest {

    @Test
    void onlyActivePlatformAdminsAreExemptFromTheMembershipCheck() throws Exception {
        String resource = "mapper/auth/PlatformUserTenantMapper.xml";
        Configuration config = new Configuration();
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        MappedStatement statement =
                config.getMappedStatement(PlatformUserTenantMapper.class.getName() + ".hasNonAdminMember");
        BoundSql sql = statement.getBoundSql(Map.of("tenantId", "platform"));
        assertThat(sql.getParameterMappings()).extracting(p -> p.getProperty()).containsExactly("tenantId");
        assertThat(sql.getSql()).contains("ut.tenant_id = ?", "not exists", "ur.user_id = ut.user_id",
                "r.`scope` = 'PLATFORM'", "r.`code` = 'admin'", "r.`status` = 1", "r.deleted_at is null");
    }
}
