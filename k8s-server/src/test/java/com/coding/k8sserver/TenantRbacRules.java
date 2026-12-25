package com.coding.k8sserver;

import com.coding.common.models.k8s.dto.PolicyRuleDTO;
import com.coding.common.models.k8s.dto.RulesPayload;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 读取新安装实际使用的内置模板，避免测试单独维护一份授权数据。
 *
 * @param rules 内置租户角色的授权规则
 */
public record TenantRbacRules(List<PolicyRuleDTO> rules) {
    public static TenantRbacRules installed() throws IOException {
        String sql = Files.readString(Path.of("../platform-data/src/main/resources/db/install.sql"));
        Matcher row =
                Pattern.compile("\\('builtin_tenant_ns_admin',\\s*'[^']*',\\s*'[^']*',\\s*'([^']+)'").matcher(sql);
        assertThat(row.find()).as("内置租户模板").isTrue();
        return new TenantRbacRules(JsonMapper.builder().build().readValue(row.group(1), RulesPayload.class).rules());
    }

    public boolean allows(String group, String resource, String verb) {
        return rules.stream().anyMatch(rule ->
                (rule.getResourceNames() == null || rule.getResourceNames().isEmpty())
                && matches(rule.getApiGroups(), group) && matches(rule.getResources(), resource)
                && matches(rule.getVerbs(), verb));
    }

    private static boolean matches(List<String> values, String name) {
        return values != null && (values.contains(name) || values.contains("*"));
    }

    public void require(String group, String resource, String... verbs) {
        for (String verb : verbs) {
            assertThat(allows(group, resource, verb)).as("%s %s/%s", verb, group, resource).isTrue();
        }
    }
}
