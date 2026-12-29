package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PolicyRuleDTO;
import com.coding.common.utils.K8sNaming;
import com.coding.common.utils.ULIDGenerator;
import com.coding.data.mapper.auth.PlatformTenantNamespaceMapper;
import com.coding.data.mapper.k8s.PlatformRbacTemplateMapper;
import com.coding.data.models.k8s.PlatformRbacTemplate;
import com.coding.platformapi.models.RbacTemplateVO;
import com.coding.platformapi.models.RulesPayload;
import com.coding.platformapi.models.TemplateCreateRequest;
import com.coding.platformapi.models.TemplateKeyRequest;
import com.coding.platformapi.models.TemplateUpdateRequest;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import tools.jackson.databind.json.JsonMapper;

import java.sql.Date;
import java.util.ArrayList;
import java.util.List;

/**
 * RBAC 模板管理：模板 = ClusterRole 规则集（tn-tpl-<name>），保存后同步各启用集群
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class RbacTemplateService {

    private final PlatformRbacTemplateMapper templateMapper;
    private final PlatformTenantNamespaceMapper allocationMapper;
    private final K8sProvisioningService provisioning;
    private final JsonMapper jsonMapper;

    /** 创建模板。 */
    public RbacTemplateVO create(TemplateCreateRequest req) {
        K8sNaming.validateRawName(req.getName(), K8sNaming.TEMPLATE_ROLE_PREFIX, "name");
        if (templateMapper.selectByName(req.getName()) != null) {
            throw new CloudPlatformException(EnumResponseType.RESOURCE_EXIST);
        }
        validateRules(req.getRules());

        Date now = new Date(System.currentTimeMillis());
        PlatformRbacTemplate template = new PlatformRbacTemplate();
        template.setId(ULIDGenerator.generateULID());
        template.setName(req.getName());
        template.setDescription(req.getDescription());
        template.setRules(jsonMapper.writeValueAsString(new RulesPayload(req.getRules())));
        template.setBuiltIn(0);
        template.setCreatedAt(now);
        template.setUpdatedAt(now);
        // 先保存自定义模板，后续集群同步以该模板的标识和规则为准。
        templateMapper.insert(template);

        // 将已序列化的模板规则解析为调用方可查看的规则列表。
        RbacTemplateVO result = toVO(template);
        // 尝试同步到全部启用的集群，失败的集群单独列在响应中。
        result.setSyncFailedClusters(provisioning.syncTemplateToAllEnabledClusters(template));
        return result;
    }

    /** 模板列表。 */
    public List<RbacTemplateVO> list() {
        return templateMapper.listAll().stream().map(this::toVO).toList();
    }

    /**
     * 把 DB 里的全部模板重下发到所有启用集群（best-effort，同保存模板时的 sync）。
     *
     * <p>为什么需要它：平台只在「保存模板」时同步。迁移直接改库里的 rules（本批给租户 SA 补
     * {@code controllerrevisions} 读权限）不会自动落到各集群已有的 {@code tn-tpl-*} ClusterRole 上 ——
     * 没有这一步，租户回滚 StatefulSet/DaemonSet 会因缺权限 403。
     * <p>方向是单向的：DB 是唯一真相，集群侧的手工改动会被覆盖（与保存模板同一语义）。
     *
     * @return 全部下发成功时返回处理过的模板数。部分失败时汇总报告，其他集群和模板继续执行。
     */
    public int syncAll() {
        List<PlatformRbacTemplate> templates = templateMapper.listAll();
        ArrayList<String> failures = new ArrayList<String>();
        for (PlatformRbacTemplate t : templates) {
            List<String> failed = provisioning.syncTemplateToAllEnabledClusters(t);
            if (!failed.isEmpty()) {
                failures.add(t.getName() + "（" + String.join("、", failed) + "）");
            }
        }
        if (!failures.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.ERROR,
                    "以下模板未能同步到括号中的集群，请检查连接和权限后重试。"
                            + String.join("、", failures));
        }
        log.info("RBAC 模板重下发：{} 个模板", templates.size());
        return templates.size();
    }

    /** 模板详情。 */
    public RbacTemplateVO get(TemplateKeyRequest req) {
        // 先核对模板仍存在，再解析存储的规则并生成详情。
        return toVO(require(req.getId()));
    }

    /**
     * 更新描述/规则（内置模板不可改；名称创建后不可改，避免各集群改名）
     */
    public RbacTemplateVO update(TemplateUpdateRequest req) {
        PlatformRbacTemplate existing = require(req.getId());
        if (existing.getBuiltIn() == 1) {
            throw new CloudPlatformException(EnumResponseType.RBAC_TEMPLATE_BUILTIN_PROTECTED);
        }
        if (req.getRules() != null) {
            validateRules(req.getRules());
        }

        PlatformRbacTemplate upd = new PlatformRbacTemplate();
        upd.setId(existing.getId());
        upd.setDescription(req.getDescription());
        if (req.getRules() != null) {
            upd.setRules(jsonMapper.writeValueAsString(new RulesPayload(req.getRules())));
        }
        upd.setUpdatedAt(new Date(System.currentTimeMillis()));
        // 仅更新本次提供的字段，未提交规则时保留原规则。
        templateMapper.updateByPrimaryKeySelective(upd);

        // 重新读取完整模板，避免把局部修改对象当作完整同步内容。
        PlatformRbacTemplate reloaded = templateMapper.selectByPrimaryKey(existing.getId());
        // 响应按重读后的规则生成，未修改的字段也从原记录恢复。
        RbacTemplateVO result = toVO(reloaded);
        // 是否向启用的集群同步取决于请求中是否携带规则。仅修改描述时跳过同步。
        if (req.getRules() != null) {
            result.setSyncFailedClusters(provisioning.syncTemplateToAllEnabledClusters(reloaded));
        }
        return result;
    }

    /**
     * 删除：内置保护 + 引用保护，软删后 best-effort 清理各集群 ClusterRole
     */
    public void delete(TemplateKeyRequest req) {
        PlatformRbacTemplate template = require(req.getId());
        if (template.getBuiltIn() == 1) {
            throw new CloudPlatformException(EnumResponseType.RBAC_TEMPLATE_BUILTIN_PROTECTED);
        }
        if (allocationMapper.countByRoleTemplate(template.getId()) > 0) {
            throw new CloudPlatformException(EnumResponseType.RBAC_TEMPLATE_IN_USE);
        }
        Date now = new Date(System.currentTimeMillis());
        templateMapper.softDelete(template.getId(), now);
        provisioning.deleteTemplateClusterRoleEverywhere(template);
        log.info("RBAC 模板 {} 已删除", template.getId());
    }

    private void validateRules(List<PolicyRuleDTO> rules) {
        if (rules == null || rules.isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "rules 不能为空");
        }
        for (PolicyRuleDTO rule : rules) {
            if (rule.getVerbs() == null || rule.getVerbs().isEmpty()) {
                throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION, "每条规则的 verbs 不能为空");
            }
            boolean hasResources = rule.getResources() != null && !rule.getResources().isEmpty();
            boolean hasUrls = rule.getNonResourceURLs() != null && !rule.getNonResourceURLs().isEmpty();
            if (!hasResources && !hasUrls) {
                throw new CloudPlatformException(EnumResponseType.BEAN_VALIDATION_EXCEPTION,
                        "每条规则 resources / nonResourceURLs 至少填一项");
            }
        }
    }

    private PlatformRbacTemplate require(String id) {
        PlatformRbacTemplate template = templateMapper.selectByPrimaryKey(id);
        if (template == null) {
            throw new CloudPlatformException(EnumResponseType.RBAC_TEMPLATE_NOT_EXIST);
        }
        return template;
    }

    private RbacTemplateVO toVO(PlatformRbacTemplate template) {
        RbacTemplateVO vo = new RbacTemplateVO();
        vo.setId(template.getId());
        vo.setName(template.getName());
        vo.setDescription(template.getDescription());
        vo.setBuiltIn(template.getBuiltIn());
        vo.setCreatedAt(template.getCreatedAt());
        vo.setUpdatedAt(template.getUpdatedAt());
        if (StringUtils.hasText(template.getRules())) {
            vo.setRules(provisioning.parseRules(template.getRules()));
        }
        return vo;
    }
}
