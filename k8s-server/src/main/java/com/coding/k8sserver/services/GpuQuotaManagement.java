package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.data.mapper.k8s.GpuQuotaPolicyMapper;
import com.coding.data.models.k8s.GpuQuotaPolicy;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.*;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.util.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.json.JsonMapper;

@Service
@RequiredArgsConstructor
@Slf4j
public class GpuQuotaManagement {
    private final KubernetesClientFactory clients;
    private final GpuQuotaLedger ledger;
    private final GpuQuotaPolicyMapper policies;
    private final GpuQuotaWebhookRegistration webhook;
    private final TransactionTemplate tx;
    private static final JsonMapper JSON = JsonMapper.builder().build();

    private record Plan(boolean nativeGuard, List<GpuQuotaLedger.Rule> rows) {
        boolean needsWebhook() {
            return !nativeGuard || rows.stream().anyMatch(row -> "ADMISSION".equals(row.mode()));
        }
    }
    private record Target(String cluster, String ns, String uid, KubernetesClient client) {}
    private Target target(String cluster,String ns) {
        if (cluster == null || cluster.isBlank() || ns == null || ns.length() > 63
                || !ns.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?")) throw invalid("请选择集群和命名空间");
        var client = clients.getAdminClient(cluster);
        var current = client.namespaces().withName(ns).get();
        if (current == null || current.getMetadata().getUid() == null || current.getMetadata().getDeletionTimestamp() != null)
            throw invalid("命名空间不存在或正在删除");
        return new Target(cluster, ns, current.getMetadata().getUid(), client);
    }

    public View read(Query query) { return view(target(query.clusterId(),query.namespace())); }

    public View enableAdmission(Change change) {
        var t = target(change.clusterId(),change.namespace());
        tx.executeWithoutResult(status -> {
            lockForChange(t,change);
            webhook.install(t.cluster,t.ns,t.uid);
        });
        return view(t);
    }

    public View disableAdmission(Change change) {
        var t = target(change.clusterId(), change.namespace());
        tx.executeWithoutResult(status -> {
            var policy = lockForChange(t, change);
            if (policy.getRevision() > 0) {
                var plan = stored(policy);
                if (plan.rows().stream().anyMatch(row -> "ADMISSION".equals(row.mode()))
                        || !plan.nativeGuard() && !plan.rows().isEmpty()) {
                    throw invalid("请先撤销依赖 GPU 准入的分规格额度，再停用回调");
                }
                if (!"READY".equals(policy.getStatus()))
                    throw invalid("请先等待额度变更生效，再停用 GPU 准入");
                if (!plan.nativeGuard()) policies.retire(t.cluster, t.ns, t.uid, policy.getRevision());
            }
            webhook.uninstall(t.cluster, t.ns, t.uid);
        });
        return view(t);
    }

    public View apply(Change change) {
        var t = target(change.clusterId(),change.namespace());
        tx.executeWithoutResult(status -> {
            var policy = lockForChange(t,change);
            var rules = GpuQuotaRules.observe(t.client);
            var previous = ledger.rules(t.cluster,t.ns,t.uid);
            boolean online = webhook.verified(t.cluster,t.ns,t.uid);
            var desired = merge(previous,change,rules,online);
            ledger.replace(t.cluster,t.ns,t.uid,desired);
            boolean useNativeGuard = policy.getRevision() > 0 && stored(policy).nativeGuard()
                    || desired.stream().anyMatch(r -> "NATIVE_KEY".equals(r.mode()));
            if (!useNativeGuard && !online) throw invalid("通用键执行需要已验证的准入服务");
            var plan = new Plan(useNativeGuard,desired);
            if (policies.start(t.cluster,t.ns,t.uid,policy.getRevision(),JSON.writeValueAsString(plan)) != 1)
                throw invalid("额度版本已变更，请刷新后重试");
        });
        synchronize(t);
        return view(t);
    }

    static List<GpuQuotaLedger.Rule> merge(List<GpuQuotaLedger.Rule> previous, Change change,
                                          GpuQuotaRules rules, boolean online) {
        var limits = change.limits() == null ? Map.<String,java.math.BigDecimal>of() : change.limits();
        var revoke = change.revoke() == null ? List.<String>of() : change.revoke();
        if (limits.isEmpty() && revoke.isEmpty()) throw invalid("请提交至少一项额度变更");
        var desired = new TreeMap<String,GpuQuotaLedger.Rule>();
        previous.forEach(row -> desired.put(row.specId(),row));
        for (String id : revoke) {
            if (id == null || limits.containsKey(id) || desired.remove(id) == null) throw invalid("无效或重复的撤销项：" + id);
        }
        var modes = rules.modes(online);
        limits.forEach((id,hard) -> {
            String mode = modes.get(id);
            if (mode == null || "TOTAL_ONLY".equals(mode)) throw invalid("该规格尚不具备分项执行能力：" + id);
            long cards;
            try {
                if (hard == null || hard.signum() < 0) throw invalid("额度必须为非负整数张数");
                cards = hard.longValueExact();
            } catch (ArithmeticException e) {
                throw invalid("额度必须为可表示的非负整数张数");
            }
            var prior = desired.get(id);
            if (prior != null && !rules.matchesGrant(id,prior.resourceKey(),prior.mode()))
                throw invalid("GPU 资源键或执行方式已变化，请核对并撤销旧授权后重新申请：" + id);
            desired.put(id,new GpuQuotaLedger.Rule(id,rules.resourceKeys().get(id),rules.selectors(id),cards,mode));
        });
        var result = List.copyOf(desired.values());
        execution(result,rules);
        return result;
    }

    // 总额使用授权快照，准入只允许当前能可信识别且仍匹配原资源键的规格。
    private record Execution(Map<String,Long> hard, Map<String,Long> eligible) {}

    private static Execution execution(List<GpuQuotaLedger.Rule> rows, GpuQuotaRules rules) {
        var limits = new TreeMap<String,Long>();
        var keys = new TreeMap<String,String>();
        var eligible = new TreeMap<String,Long>();
        var dedicated = new HashSet<String>();
        for (var row : rows) {
            String id = row.specId(), key = row.resourceKey();
            boolean shared = GpuQuotaRules.GENERIC.equals(key);
            String expectedMode = shared ? "ADMISSION" : "NATIVE_KEY";
            if (limits.putIfAbsent(id,row.hard()) != null || !expectedMode.equals(row.mode()))
                throw invalid("GPU 授权重复或执行方式无效：" + id);
            if (!shared && !dedicated.add(key))
                throw invalid("独立 GPU 资源键已绑定其他规格，请先核对原授权：" + key);
            keys.put(id,key);
            if (rules.matchesGrant(id,key,row.mode())) eligible.put(id,row.hard());
        }
        return new Execution(rules.hardLimits(limits,keys),eligible);
    }

    private GpuQuotaPolicy lockForChange(Target t,Change change) {
        if (!t.uid.equals(change.namespaceUid()) || change.revision() == null) throw invalid("请刷新命名空间身份和额度版本");
        policies.ensure(t.cluster,t.ns,t.uid);
        var policy = policies.lock(t.cluster,t.ns);
        if (!t.uid.equals(target(t.cluster,t.ns).uid)) throw invalid("命名空间身份已变更");
        if (!t.uid.equals(policy.getNamespaceUid())) {
            policies.reset(t.cluster,t.ns,policy.getNamespaceUid(),t.uid);
            policy = policies.lock(t.cluster,t.ns);
        }
        if (policy.getRevision() != change.revision()) throw invalid("额度版本已变更，请刷新后重试");
        return policy;
    }

    private void synchronize(Target t) {
        tx.executeWithoutResult(status -> {
            var policy = policies.lock(t.cluster,t.ns);
            if (policy == null || !t.uid.equals(policy.getNamespaceUid()) || policy.getRevision() == 0) return;
            try {
                var rules = GpuQuotaRules.observe(t.client);
                var plan = stored(policy);
                var rows = plan.rows();
                if (plan.needsWebhook() && !webhook.verified(t.cluster,t.ns,t.uid)) {
                    // 核验失败只影响同步状态。保留已生效的上限，不能把暂时不可用解释为撤销授权。
                    policies.finish(t.cluster,t.ns,t.uid,policy.getRevision(),"PENDING",
                            "GPU 准入核验未通过，保留当前配额并等待重试，请核对 Webhook 规则和回调地址");
                    return;
                }
                var current = execution(rows,rules);
                // 独立资源键先建立原生上限，再由准入规则允许使用该键。
                GpuNativeQuota.apply(t.client,t.ns,t.uid,current.hard());
                if (plan.nativeGuard()) GpuNativeGuard.apply(t.client,t.ns,t.uid,rules,current.eligible());
                boolean ready = GpuNativeQuota.effective(t.client,t.ns,t.uid,current.hard())
                        && (!plan.nativeGuard() || GpuNativeGuard.effective(t.client,t.ns,t.uid,rules,current.eligible()));
                policies.finish(t.cluster,t.ns,t.uid,policy.getRevision(),ready ? "READY" : "PENDING",
                        ready ? null : "等待 API Server 确认配额和准入策略生效");
            } catch (RuntimeException error) {
                log.warn("GPU quota synchronization {}/{} revision {}",t.cluster,t.ns,policy.getRevision(),error);
                policies.finish(t.cluster,t.ns,t.uid,policy.getRevision(),"PENDING",reason(error));
            }
        });
    }

    static boolean requiresAdmission(GpuQuotaPolicy policy) {
        return stored(policy).needsWebhook();
    }

    private static Plan stored(GpuQuotaPolicy policy) {
        return JSON.readValue(policy.getDesiredJson(),Plan.class);
    }

    @Scheduled(fixedDelayString="${platform.gpu.quota.policy-retry-ms:60000}", initialDelayString="${platform.gpu.quota.initial-delay-ms:30000}")
    public void retry() {
        try {
            webhook.reconcileGateways();
        } catch (RuntimeException failure) {
            log.warn("GPU 准入入口对账失败，原因类型 {}", failure.getClass().getSimpleName());
        }
        for (var policy : policies.managed()) {
            try {
                webhook.policyCheckpoint();
                String cluster = policy.getClusterId();
                String ns = policy.getNamespaceName();
                var client = clients.getAdminClient(cluster);
                var current = client.namespaces().withName(ns).get();
                if (current == null || !policy.getNamespaceUid().equals(current.getMetadata().getUid())) {
                    policies.retire(cluster,ns,policy.getNamespaceUid(),policy.getRevision());
                } else if (current.getMetadata().getDeletionTimestamp() == null) {
                    synchronize(new Target(cluster,ns,policy.getNamespaceUid(),client));
                }
            } catch (RuntimeException e) {
                log.warn("GPU quota retry {}/{}: {}",policy.getClusterId(),policy.getNamespaceName(),reason(e));
            }
        }
    }

    public GpuRequestOptions options(Query query) {
        String cluster = query.clusterId();
        if (query.namespace() == null) {
            var rules = GpuQuotaRules.observe(clients.getAdminClient(cluster));
            boolean canRegister = rules.resourceKeys().containsValue(GpuQuotaRules.GENERIC) && webhook.canRegister(cluster);
            var options = rules.modes(canRegister).entrySet().stream().map(e -> {
                String id = e.getKey();
                String mode = "ADMISSION".equals(e.getValue()) ? "VERIFY_ON_APPROVAL" : e.getValue();
                return new GpuRequestOptions.Option(id,rules.product(id),rules.nominalGb(id),rules.resourceKeys().get(id),
                        mode,null,null,null);
            }).toList();
            return new GpuRequestOptions(null,0,"NEW",options,Map.of());
        }
        var t = target(cluster,query.namespace());
        var rules = GpuQuotaRules.observe(t.client);
        var view = view(t,rules);
        boolean canRegister = view.revision() == 0 && view.rows().stream().anyMatch(r -> "TOTAL_ONLY".equals(r.mode()))
                && webhook.canRegister(cluster);
        var options = view.rows().stream().map(row -> new GpuRequestOptions.Option(row.specId(),rules.product(row.specId()),
                rules.nominalGb(row.specId()),row.resourceKey(),canRegister && "TOTAL_ONLY".equals(row.mode()) ?
                "VERIFY_ON_APPROVAL" : row.mode(),row.hard(),row.used(),row.remaining())).toList();
        return new GpuRequestOptions(view.namespaceUid(),view.revision(),view.state(),options,view.totalLimits());
    }

    View read(Query query, GpuQuotaRules rules) {
        return view(target(query.clusterId(),query.namespace()),rules);
    }

    private View view(Target t) { return view(t,GpuQuotaRules.observe(t.client)); }

    private View view(Target t, GpuQuotaRules rules) {
        var policy = policies.find(t.cluster,t.ns);
        boolean managed = policy != null && t.uid.equals(policy.getNamespaceUid()) && policy.getRevision() > 0;
        long revision = managed ? policy.getRevision() : 0;
        boolean online = webhook.verified(t.cluster,t.ns,t.uid);
        var modes = rules.modes(online);
        var plan = managed ? stored(policy) : new Plan(false,List.of());
        var desired = plan.rows();
        var quotas = t.client.resourceQuotas().inNamespace(t.ns).list().getItems();
        ResourceQuota nativeQuota = null;
        var totals = new TreeMap<String,Long>();
        for (var quota : quotas) {
            if (GpuNativeQuota.NAME.equals(quota.getMetadata().getName())) nativeQuota = quota;
            if (quota.getSpec() == null || !quota.getSpec().getScopes().isEmpty() || quota.getSpec().getScopeSelector() != null) continue;
            var total = quota.getSpec().getHard().get("requests.nvidia.com/gpu");
            if (total != null) totals.put(quota.getMetadata().getName(),total.getNumericalAmount().longValueExact());
        }
        var usage = new HashMap<String,Long>();
        var state = managed ? "PENDING" : "UNMANAGED";
        String message = managed ? policy.getMessage() : null;
        if (managed) {
            try {
                ledger.list(t.cluster,t.ns,t.uid).forEach(v -> usage.put(v.rule().specId(),v.used()));
                var current = execution(desired,rules);
                if ((!plan.needsWebhook() || online) && GpuNativeQuota.effective(t.client,t.ns,t.uid,current.hard())
                        && (!plan.nativeGuard() || GpuNativeGuard.effective(t.client,t.ns,t.uid,rules,current.eligible()))
                        && desired.stream().allMatch(r -> usage.containsKey(r.specId()) && (r.hard() == 0 || usage.get(r.specId()) <= r.hard()))) {
                    state = "EFFECTIVE";
                    message = null;
                } else if (message == null) message = "等待集群确认目标额度";
            } catch (RuntimeException e) {
                state = "ERROR";
                message = reason(e);
            }
            if (!"EFFECTIVE".equals(state) && "READY".equals(policy.getStatus()))
                policies.finish(t.cluster,t.ns,t.uid,revision,"PENDING",message);
        }
        var byId = new TreeMap<String,GpuQuotaLedger.Rule>();
        desired.forEach(r -> byId.put(r.specId(),r));
        var ids = new TreeSet<>(modes.keySet());
        ids.addAll(byId.keySet());
        var rows = new ArrayList<Row>();
        for (String id : ids) {
            var row = byId.get(id);
            var key = row == null ? rules.resourceKeys().get(id) : row.resourceKey();
            boolean unavailable = row != null && !rules.matchesGrant(id,key,row.mode());
            var mode = unavailable ? "UNAVAILABLE" : modes.getOrDefault(id,"UNAVAILABLE");
            Long hard = row == null ? null : row.hard();
            Long used = row == null ? usage.get(id) : "NATIVE_KEY".equals(row.mode()) ? GpuNativeQuota.used(nativeQuota,key) : usage.get(id);
            Long remaining = "EFFECTIVE".equals(state) && hard != null && used != null ? Math.max(0L,hard-used) : null;
            rows.add(new Row(id,key,mode,hard,used,remaining,unavailable ? List.of() : rules.selectors(id)));
        }
        if ("EFFECTIVE".equals(state)) {
            var notices = new ArrayList<String>();
            for (var row : rows) {
                if (!"UNAVAILABLE".equals(row.mode())) continue;
                String reason = rules.resourceKeys().containsKey(row.specId())
                        ? "资源键或执行方式变化，需复核" : "暂无可识别的整卡供给";
                notices.add(row.specId() + " " + reason);
            }
            if (!notices.isEmpty()) message = "已保留原额度，暂停以下规格的新申请：" + String.join("，",notices);
        }
        var latest = policies.find(t.cluster,t.ns);
        long currentRevision = latest != null && t.uid.equals(latest.getNamespaceUid()) ? latest.getRevision() : 0;
        if (currentRevision != revision || !t.uid.equals(target(t.cluster,t.ns).uid))
            throw invalid("读取期间命名空间或额度版本已变更，请刷新");
        var entry = webhook.state(t.cluster,t.ns,t.uid);
        return new View(t.uid,revision,state,message,online,rows,totals,online || entry != null && entry.installed(),
                entry == null ? null : entry.endpoint(), entry == null ? null : entry.policy());
    }

    private static String reason(RuntimeException e) {
        String message = e instanceof IllegalArgumentException || e instanceof IllegalStateException ? e.getMessage() : null;
        if (message == null) return "无法验证集群配额，请检查控制面权限、连接和服务日志";
        return message.substring(0,Math.min(500,message.length()));
    }

    private static IllegalArgumentException invalid(String reason) { return new IllegalArgumentException(reason); }
}
