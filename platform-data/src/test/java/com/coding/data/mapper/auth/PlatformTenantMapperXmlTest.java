package com.coding.data.mapper.auth;

import com.coding.data.models.auth.PlatformTenant;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.util.Date;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证租户选择性更新对软删除状态的保存。 */
class PlatformTenantMapperXmlTest {

    @Test
    void selectiveUpdatePersistsSoftDeletionWithoutChangingStatus() throws Exception {
        String resource = "mapper/auth/PlatformTenantMapper.xml";
        Configuration config = new Configuration();
        String allocations = "mapper/auth/PlatformTenantNamespaceMapper.xml";
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(allocations)) {
            new XMLMapperBuilder(input, config, allocations, config.getSqlFragments()).parse();
        }
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        MappedStatement update =
                config.getMappedStatement(PlatformTenantMapper.class.getName() + ".updateByPrimaryKeySelective");
        PlatformTenant tenant = new PlatformTenant();
        tenant.setId("test-tenant");
        tenant.setUpdatedAt(new Date());
        assertThat(update.getBoundSql(tenant).getSql()).doesNotContain("deleted_at");

        tenant.setDeletedAt(tenant.getUpdatedAt());
        assertThat(update.getBoundSql(tenant).getSql()).contains("deleted_at = ?").doesNotContain("`status`");
    }
}
