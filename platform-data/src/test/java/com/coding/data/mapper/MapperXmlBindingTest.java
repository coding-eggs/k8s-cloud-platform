package com.coding.data.mapper;

import com.coding.data.mapper.auth.NamespaceRequestMapper;
import org.apache.ibatis.builder.xml.XMLMapperBuilder;
import org.apache.ibatis.io.ResolverUtil;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;

import java.lang.reflect.Modifier;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MapperXmlBindingTest {
    private final Configuration config = new Configuration();

    @Test
    void everyMapperMethodHasAnXmlStatement() throws Exception {
        var resolver = new PathMatchingResourcePatternResolver();
        for (var resource : resolver.getResources("classpath*:mapper/**/*.xml")) {
            try (var input = resource.getInputStream()) {
                new XMLMapperBuilder(input, config, resource.getDescription(), config.getSqlFragments()).parse();
            }
        }
        var interfaces = new ResolverUtil<>().find(
                type -> type.isInterface() && type.getSimpleName().endsWith("Mapper"),
                "com.coding.data.mapper").getClasses();
        assertThat(interfaces).isNotEmpty();
        for (var mapper : interfaces) {
            for (var method : mapper.getDeclaredMethods()) {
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
        try (var input = getClass().getClassLoader().getResourceAsStream(resource)) {
            new XMLMapperBuilder(input, config, resource, config.getSqlFragments()).parse();
        }
        var soon = config.getMappedStatement(NamespaceRequestMapper.class.getName() + ".soon");
        assertThat(soon.getBoundSql(Map.of()).getSql()).doesNotContain("tenant_id");
        assertThat(soon.getBoundSql(Map.of("tenant", "t1")).getSql()).contains("tenant_id");
        var queue = config.getMappedStatement(NamespaceRequestMapper.class.getName() + ".reviewQueue");
        assertThat(queue.getBoundSql(Map.of("pendingOnly", false)).getSql()).doesNotContain("r.status");
        assertThat(queue.getBoundSql(Map.of("pendingOnly", true)).getSql()).contains("r.status");
    }
}
