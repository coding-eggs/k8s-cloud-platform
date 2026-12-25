package com.coding.platformapi.models;

import com.coding.common.models.k8s.dto.PolicyRuleDTO;

import java.util.List;

/**
 * 模板规则 JSON 的包装结构（platform_rbac_template.rules 列 = {"rules":[...]}）
 *
 * @param rules 角色模板中的授权规则
 */
public record RulesPayload(List<PolicyRuleDTO> rules) {
}
