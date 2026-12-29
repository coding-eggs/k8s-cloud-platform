package com.coding.platformapi.services;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import com.coding.common.models.k8s.dto.PrometheusRuleDTO;
import com.coding.data.mapper.k8s.K8sClusterMapper;
import com.coding.data.models.k8s.K8sCluster;
import com.coding.platformapi.k8s.K8sClient;
import com.coding.platformapi.metrics.AllocationMetrics;
import com.coding.platformapi.metrics.PromRulesClient;
import com.coding.platformapi.metrics.RuleRuntimeMatcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * PrometheusRule 业务层。与 ServiceMonitorService 一样是透传 —— 只多**一条**本平台自己的规则。
 *
 * <p><b>代打 {@code labels.namespace}</b>：Alertmanager 推到平台的 payload 里没有
 * 「这条规则是谁建的」这个字段，{@code labels.namespace} 是唯一能带过来的归属线索，
 * 而它是**规则作者自己填的**、不可信。平台在下发时覆写它，是唯一能保证归属可信的写法
 * （见 docs/development/observability.md §4）。
 *
 * <p>只打 {@code alert} 规则：{@code record} 规则不产生告警，给它打 namespace 只会污染指标标签。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PrometheusRuleService {

    private final K8sClient k8s;
    private final K8sClusterMapper clusterMapper;
    private final PromRulesClient promRules;
    private final RuleNotifyBinder notifyBinder;
    /** 新建要求 Prometheus Operator 可用（功能码 servicemonitor）；编辑已有规则不拦 */
    private final ComponentFeatureGuard featureGuard;

    /** 规则刚建、Prometheus 还没 reload 的宽限期。覆盖 prometheus-operator 的 reload 延迟。 */
    private static final Duration LOAD_GRACE = Duration.ofMinutes(5);

    /**
     * CRD 里 {@code interval / for / keep_firing_for / query_offset} 的格式要求
     * （prometheus-operator 的 Duration 类型，与 apiserver 的 schema 一字不差）。
     *
     * <p>写成纯数字会被 apiserver 以 422 拒掉，而回给用户的是 fabric8 的
     * {@code KubernetesClientException} 加一坨 Status —— 这里先拦，报「要写成 30s」。
     */
    private static final Pattern CRD_DURATION = Pattern.compile(
            "^(0|(([0-9]+)y)?(([0-9]+)w)?(([0-9]+)d)?(([0-9]+)h)?"
                    + "(([0-9]+)m)?(([0-9]+)s)?(([0-9]+)ms)?)$");

    /** 列出 PrometheusRule。 */
    public List<PrometheusRuleDTO> list(PrometheusRuleDTO query) {
        List<PrometheusRuleDTO> out = k8s.list(query);
        enrich(out, query.getClusterId());
        return out;
    }

    /**
     * 查询 PrometheusRule。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public PrometheusRuleDTO get(String name, String tenantId, String clusterId, String namespace) {
        PrometheusRuleDTO out = k8s.get(dto(name, tenantId, clusterId, namespace));
        if (out != null) {
            // 从规则标签和注解还原严重度、摘要、详情和处置链接。
            fillPlatformFields(out);         // labels.severity / annotations.summary → 平台侧字段
            // 按规则的绑定记录补齐通知渠道与收件人，这些信息不能只靠集群清单还原。
            notifyBinder.fill(out);          // 平台侧字段不在 CR 里，得从绑定表补回来
            // 再按这份规则自己的创建时间和匹配结果补充 Prometheus 运行状态。
            enrich(List.of(out), clusterId);
        }
        return out;
    }

    /**
     * 查询 PrometheusRule YAML（只读展示）。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public String yaml(String name, String tenantId, String clusterId, String namespace) {
        return k8s.yaml(dto(name, tenantId, clusterId, namespace));
    }

    /** 创建 PrometheusRule。 */
    public PrometheusRuleDTO create(PrometheusRuleDTO body) {
        // 新增规则前确认集群具备监控能力。
        featureGuard.require(body.getClusterId(), ComponentFeatureGuard.SERVICE_MONITOR, "创建告警规则");
        // 校验规则内容，将命名空间、告警级别和通知标识写入对应的标签或注解。
        stampNamespace(body);
        // ⚠️ 先校验、再剥离、再写集群、**最后**写绑定：
        //   - 参数不对要在什么都没改的前提下被拒（不是写完 K8s 对象才报错）；
        //   - 集群写失败时不该留下绑定（否则一条不存在的规则也能挂收件人）。
        String channel = body.getNotifyChannel();
        List<String> userIds = body.getNotifyUserIds();
        // 写入集群前先核对当前租户可使用的通知渠道和接收人。
        notifyBinder.validate(body.getTenantId(), channel, userIds);
        // 清除只供平台表单使用的字段，保留已写入规则的标签和注解。
        stripPlatformFields(body);
        // 创建集群资源，失败时不会继续写通知绑定。
        PrometheusRuleDTO out = k8s.create(body);
        // 使用剥离前保留的渠道和用户列表，按集群、空间和规则名保存绑定。
        notifyBinder.bind(body.getClusterId(), body.getTenantId(), body.getNamespace(),
                body.getName(), channel, userIds);
        return out;
    }

    /** 更新 PrometheusRule。 */
    public PrometheusRuleDTO update(PrometheusRuleDTO body) {
        // 更新时重新校验表达式和时长，并按当前表单重建规则的保留字段。
        stampNamespace(body);
        String channel = body.getNotifyChannel();
        List<String> userIds = body.getNotifyUserIds();
        // 先校验修改后的渠道和收件人，避免集群规则已更新才发现绑定无效。
        notifyBinder.validate(body.getTenantId(), channel, userIds);
        // 移除平台专用字段，通知绑定另用上面保存的原始值。
        stripPlatformFields(body);
        // 提交规则变更，执行面失败时保留原通知绑定。
        PrometheusRuleDTO out = k8s.update(body);
        // 集群更新成功后再按同一规则标识同步通知绑定。
        notifyBinder.bind(body.getClusterId(), body.getTenantId(), body.getNamespace(),
                body.getName(), channel, userIds);
        return out;
    }

    /**
     * 删除 PrometheusRule。
     *
     * @param name 目标名称
     * @param tenantId 租户标识
     * @param clusterId 目标集群标识
     * @param namespace 资源所属的命名空间
     */
    public void delete(String name, String tenantId, String clusterId, String namespace) {
        // 先删除指定集群和命名空间中的规则，失败时不移除平台绑定。
        k8s.delete(dto(name, tenantId, clusterId, namespace));
        // 按同一集群、命名空间和规则名清除收件人关联。
        notifyBinder.unbind(clusterId, namespace, name);
    }

    /**
     * 附着运行状态。**整个 list 只打 Prometheus 一次**（一次响应可能有几百 KB，
     * 不能按规则条数打）。任何失败都降级成"不附着"，**绝不让它影响 CRUD**
     * —— 与 ServiceMonitorService 的 relabelLabels/metricNames 同一口径。
     *
     * <p>⚠️ {@code match} 的第二个参数逐条传单元素 list：契约是「一个 CR 一份 runtime」，
     * 而 missing 判定要看这个 CR 自己的 {@code creationTime} —— 传整个 list 会让一条老规则的
     * missing 连累新规则。
     */
    private void enrich(List<PrometheusRuleDTO> rules, String clusterId) {
        if (rules == null || rules.isEmpty() || !StringUtils.hasText(clusterId)) {
            return;
        }
        K8sCluster cluster = clusterMapper.selectByPrimaryKey(clusterId);
        if (cluster == null || !StringUtils.hasText(cluster.getPrometheusUrl())) {
            return;                                     // 没配就不探，与 SM/PM 同口径
        }
        String base = cluster.getPrometheusUrl().replaceAll("/+$", "");
        try {
            List<PromRulesClient.RuleGroup> groups = promRules.groups(base);
            // ⚠️ 歧义必须**先在整个列表上算一次**：下面逐条 match（宽限期要看各自的 creationTime），
            //    单条调用时 match 内部的守卫看不全候选集 —— 那种情况下两份同前缀的 CR 会各自认领同一个文件。
            Set<String> ambiguous = RuleRuntimeMatcher.ambiguousPrefixes(rules);
            for (PrometheusRuleDTO r : rules) {
                boolean isAmbiguous = r.getNamespace() != null && r.getName() != null
                        && ambiguous.contains(RuleRuntimeMatcher.filePrefix(r));
                r.setRuntime(isAmbiguous
                        ? RuleRuntimeMatcher.unknown()
                        : RuleRuntimeMatcher.match(groups, List.of(r), LOAD_GRACE));
            }
        } catch (Exception e) {
            log.warn("拉取 Prometheus 规则状态失败（cluster={}），异常类型={}", clusterId, e.getClass().getSimpleName());
        }
    }

    /**
     * 内容校验 + 代打 namespace 标。
     * <p>校验放在这里而不是让 K8s API server 拒：后者的报错是
     * {@code must be specified} 这种，用户不知道该改哪儿。
     */
    private void stampNamespace(PrometheusRuleDTO body) {
        if (body.getGroups() == null || body.getGroups().isEmpty()) {
            throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                    "至少需要一组规则（groups）。");
        }
        for (PrometheusRuleDTO.Group g : body.getGroups()) {
            if (!StringUtils.hasText(g.getName())) {
                throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                        "每一组都要有组名（groups[].name）。");
            }
            checkDuration("组「" + g.getName() + "」的求值间隔 interval", g.getInterval());
            checkDuration("组「" + g.getName() + "」的 query_offset", g.getQueryOffset());
            if (g.getRules() == null || g.getRules().isEmpty()) {
                throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                        "组「" + g.getName() + "」里没有规则。");
            }
            for (PrometheusRuleDTO.Rule r : g.getRules()) {
                boolean hasAlert = StringUtils.hasText(r.getAlert());
                boolean hasRecord = StringUtils.hasText(r.getRecord());
                if (hasRecord && AllocationMetrics.reserved(r.getRecord().trim())) {
                    throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                            "该指标名称已用于平台监控，请为记录规则指定其他名称");
                }
                if (hasAlert == hasRecord) {
                    throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                            "组「" + g.getName() + "」里有一条规则 alert 与 record "
                                    + (hasAlert ? "同时给了 —— 只能给一个。" : "都没给 —— 必须给一个。"));
                }
                if (!StringUtils.hasText(r.getExpr())) {
                    throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                            "组「" + g.getName() + "」里的规则「"
                                    + (hasAlert ? r.getAlert() : r.getRecord()) + "」没有表达式（expr）。");
                }
                String ruleLabel = "组「" + g.getName() + "」里规则「"
                        + (hasAlert ? r.getAlert() : r.getRecord()) + "」";
                checkDuration(ruleLabel + " 的 for", r.getFor_());
                checkDuration(ruleLabel + " 的 keep_firing_for", r.getKeepFiringFor());
                if (hasAlert) {
                    // 以平台的为准：先复制用户那份，再覆写 namespace（不动其它标签）
                    Map<String, String> labels = r.getLabels() != null
                            ? new LinkedHashMap<>(r.getLabels()) : new LinkedHashMap<>();
                    labels.put("namespace", body.getNamespace());
                    // 严重度：编辑页的下拉是**平台侧字段**，这里拼成 Prometheus 生态约定的 labels.severity。
                    // 下拉被清空 = 删掉这个标签（不能留着旧值，否则用户以为改了、实际没改）。
                    applyReserved(labels, "severity", r.getSeverity(), ruleLabel);
                    // 通知方式：选了才写。没选**不能写空串** —— 空值会变成一个无意义的
                    // platform_notify="" 标签，投递端还得区分「没写」与「写了空」。
                    if (StringUtils.hasText(body.getNotifyChannel())) {
                        labels.put("platform_notify", body.getNotifyChannel());
                    }
                    r.setLabels(labels);

                    // 这条告警属于哪个 CR —— 投递引擎按它找通知绑定。
                    // 为什么写 annotation 而不是 label：label 值上限 63 字符，而 CR 名可达 253
                    // （长名字的规则会直接保存失败）；annotation 没有这个限制。
                    // 为什么不用集群反查：投递跑在 @Async 线程上，**没有请求上下文就没有
                    // Authorization**，k8s-server 会回 401（2026-10-20 真跑验到）。
                    Map<String, String> ann = r.getAnnotations() != null
                            ? new LinkedHashMap<>(r.getAnnotations()) : new LinkedHashMap<>();
                    if (StringUtils.hasText(body.getName())) {
                        ann.put("platform_rule", body.getName());
                    }
                    // 摘要 / 详情 / 排障链接同理：编辑页的专用输入框是平台侧字段。
                    applyReserved(ann, "summary", r.getSummary(), ruleLabel);
                    // 详情由专用字段维护，清空时同时移除旧的 description 注解。
                    applyReserved(ann, "description", r.getDescription(), ruleLabel);
                    // 处置链接单独写入 runbook_url，未填写时清除同名保留键。
                    applyReserved(ann, "runbook_url", r.getRunbookUrl(), ruleLabel);
                    r.setAnnotations(ann);
                }
            }
        }
    }

    /**
     * 下发前移除通知渠道、收件人与告警规则的表单字段。
     * 规则展示信息已写入标签和注解，通知绑定在执行面写入成功后单独保存。
     */
    private void stripPlatformFields(PrometheusRuleDTO body) {
        body.setNotifyChannel(null);
        body.setNotifyUserIds(null);
        if (body.getGroups() == null) {
            return;
        }
        for (PrometheusRuleDTO.Group g : body.getGroups()) {
            if (g.getRules() == null) {
                continue;
            }
            for (PrometheusRuleDTO.Rule r : g.getRules()) {
                r.setSeverity(null);
                r.setSummary(null);
                r.setDescription(null);
                r.setRunbookUrl(null);
            }
        }
    }

    /**
     * 读：把 {@code labels.severity} / {@code annotations.summary} 摘回平台侧字段，
     * 编辑页的严重度下拉与摘要输入框才有值。
     */
    private void fillPlatformFields(PrometheusRuleDTO dto) {
        if (dto.getGroups() == null) {
            return;
        }
        for (PrometheusRuleDTO.Group g : dto.getGroups()) {
            if (g.getRules() == null) {
                continue;
            }
            for (PrometheusRuleDTO.Rule r : g.getRules()) {
                if (r.getLabels() != null && StringUtils.hasText(r.getLabels().get("severity"))) {
                    r.setSeverity(r.getLabels().get("severity"));
                }
                if (r.getAnnotations() != null && StringUtils.hasText(r.getAnnotations().get("summary"))) {
                    r.setSummary(r.getAnnotations().get("summary"));
                }
                if (r.getAnnotations() != null && StringUtils.hasText(r.getAnnotations().get("description"))) {
                    r.setDescription(r.getAnnotations().get("description"));
                }
                if (r.getAnnotations() != null && StringUtils.hasText(r.getAnnotations().get("runbook_url"))) {
                    r.setRunbookUrl(r.getAnnotations().get("runbook_url"));
                }
            }
        }
    }

    /**
     * 保留键只能走专用字段：有值就写进去，没值就删掉。
     *
     * <p>用户直接把这些键写在通用的 labels / annotations 里时，值会被本方法丢掉 ——
     * 记一条 warn，免得「我明明写了 summary，怎么没了」变成无头案。
     */
    private static void applyReserved(Map<String, String> container, String key,
                                      String value, String ruleLabel) {
        if (StringUtils.hasText(value)) {
            container.put(key, value);
            return;
        }
        if (StringUtils.hasText(container.get(key))) {
            log.warn("{} 的 {} 被忽略：该键由平台字段独管，只能通过对应输入框设置", ruleLabel, key);
        }
        container.remove(key);
    }

    /**
     * 校验 CRD 的时长字段。**空值放行**（留空 = 用 Prometheus 默认）。
     *
     * <p>不校验的后果：apiserver 422 + fabric8 的 KubernetesClientException 原样抛给前端，
     * 用户看到一坨 Status 而不是「interval 要写成 30s」。
     */
    private static void checkDuration(String label, String value) {
        if (!StringUtils.hasText(value)) {
            return;
        }
        if (!CRD_DURATION.matcher(value.trim()).matches()) {
            throw new CloudPlatformException(EnumResponseType.PROMETHEUS_RULE_INVALID,
                    label + " 不合法：「" + value + "」。要写成带单位的时长，"
                            + "如 30s / 5m / 1h / 0（只写数字会被集群拒掉；留空表示用默认）。");
        }
    }

    private PrometheusRuleDTO dto(String name, String tenantId, String clusterId, String namespace) {
        PrometheusRuleDTO d = new PrometheusRuleDTO();
        d.setName(name);
        d.setTenantId(tenantId);
        d.setClusterId(clusterId);
        d.setNamespace(namespace);
        return d;
    }

}
