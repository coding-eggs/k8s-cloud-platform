package com.coding.data.mapper;

import com.coding.data.mapper.auth.NamespaceRequestMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.ResolverUtil;
import org.apache.ibatis.mapping.BoundSql;
import org.apache.ibatis.mapping.MappedStatement;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证 Mapper 方法与 XML 语句绑定以及动态 SQL 参数映射。 */
class MapperXmlBindingTest {
    private final Configuration config = new Configuration();

    @Test
    void everyMapperMethodHasAnXmlStatement() throws Exception {
        PathMatchingResourcePatternResolver resolver = new PathMatchingResourcePatternResolver();
        for (Resource resource : resolver.getResources("classpath*:mapper/**/*.xml")) {
            try (InputStream input = resource.getInputStream()) {
                new XMLMapperBuilder(input, config, resource.getDescription(), config.getSqlFragments()).parse();
            }
        }
        Set<Class<? extends Object>> interfaces = new ResolverUtil<>().find(
                type -> type.isInterface() && type.getSimpleName().endsWith("Mapper"),
                "com.coding.data.mapper").getClasses();
        assertThat(interfaces).isNotEmpty();
        for (Class<? extends Object> mapper : interfaces) {
            for (Method method : mapper.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) {
                    String id = mapper.getName() + "." + method.getName();
                    assertThat(config.getMappedStatement(id).getResource()).as(id).contains(".xml");
                }
            }
        }
    }

    @Test
    void namespaceFiltersAreOptional() throws Exception {
        String resource = "mapper/auth/NamespaceRequestMapper.xml";
        try (InputStream input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        MappedStatement soon = config.getMappedStatement(NamespaceRequestMapper.class.getName() + ".soon");
        BoundSql allTenants = soon.getBoundSql(Map.of());
        BoundSql oneTenant = soon.getBoundSql(Map.of("tenant", "t1"));
        assertThat(allTenants.getSql()).doesNotContainPattern("(?i)\\bWHERE\\b[\\s\\S]*\\btenant_id\\b");
        assertThat(allTenants.getParameterMappings()).isEmpty();
        assertThat(oneTenant.getSql()).containsPattern("(?i)\\bAND\\s+tenant_id\\s*=\\s*\\?");
        assertThat(oneTenant.getParameterMappings()).extracting(mapping -> mapping.getProperty()).containsExactly("tenant");
        MappedStatement queue = config.getMappedStatement(NamespaceRequestMapper.class.getName() + ".reviewQueue");
        String statusFilter = "(?i)\\bWHERE\\s+r\\.status\\s+IN\\s*\\(";
        assertThat(queue.getBoundSql(Map.of("pendingOnly", false)).getSql()).doesNotContainPattern(statusFilter);
        assertThat(queue.getBoundSql(Map.of("pendingOnly", true)).getSql()).containsPattern(statusFilter);
    }
}
