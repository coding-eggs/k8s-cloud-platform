package com.coding.k8sserver.services;

import com.coding.data.mapper.k8s.GpuQuotaMapper;
import com.coding.data.models.k8s.GpuPodClaim;
import com.coding.data.models.k8s.GpuQuotaScope;
import java.util.*;
import java.util.function.Function;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** The scope row serializes admissions, rule changes and reconciliation across all service replicas. */
@Service
public class GpuQuotaLedger {
    public record Rule(String specId, String resourceKey, List<Map<String,String>> selectors, long hard, String mode) {}
    public record View(Rule rule, long used) {}
    private record Usage(Map<String,Long> totals, Map<String,GpuPodClaim> claims) {}

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final TypeReference<List<Rule>> RULES = new TypeReference<>() {};
    private static final TypeReference<Map<String,Long>> AMOUNTS = new TypeReference<>() {};
    private final GpuQuotaMapper mapper;
    private final GpuQuotaPodInventory inventory;
    private final TransactionTemplate tx;
    private final long maxCreateLifetimeMs;

    public GpuQuotaLedger(GpuQuotaMapper mapper, GpuQuotaPodInventory inventory, TransactionTemplate tx,
                          @Value("${platform.gpu.quota.max-create-lifetime-ms:0}") long maxCreateLifetimeMs) {
        this.mapper = mapper;
        this.inventory = inventory;
        this.tx = tx;
        // Must bound the entire remaining API write, including storage, on EVERY managed apiserver.
        // A webhook timeout alone does not establish this bound. Zero retains unobserved claims.
        this.maxCreateLifetimeMs = maxCreateLifetimeMs;
    }

    public List<Rule> rules(String cluster, String namespace, String namespaceUid) {
        return tx.execute(status -> {
            var scope = mapper.lock(cluster, namespace);
            return matches(scope,namespaceUid) ? grants(rules(scope)) : List.of();
        });
    }

    public List<View> list(String cluster, String namespace, String namespaceUid) {
        return tx.execute(status -> {
            var scope = mapper.lock(cluster, namespace);
            if (!matches(scope,namespaceUid)) return List.of();
            var usage = sync(scope,true);
            var rules = rules(scope);
            approved(usage.totals(),rules);
            return rules.stream().filter(r -> !"REVOKED".equals(r.mode()) || usage.totals().containsKey(r.specId()))
                    .map(r -> new View(r,usage.totals().getOrDefault(r.specId(),0L))).toList();
        });
    }

    public void replace(String cluster, String namespace, String namespaceUid, List<Rule> rules) {
        Objects.requireNonNull(namespaceUid);
        var limits = limits(rules);
        tx.executeWithoutResult(status -> {
            mapper.ensure(cluster,namespace,namespaceUid);
            var scope = mapper.lock(cluster,namespace);
            if (!matches(scope,namespaceUid)) {
                if (!namespaceUid.equals(inventory.namespaceUid(cluster,namespace))) throw denied("命名空间 UID 已变更");
                if (!retireClaims(scope,namespaceUid)) throw denied("旧命名空间仍有未确认完成的 Pod 创建请求");
                scope.setNamespaceUid(namespaceUid);
                scope.setRulesJson("[]");
            }
            var used = sync(scope,true).totals();
            var previous = new HashMap<String,Rule>();
            rules(scope).forEach(row -> previous.put(row.specId(),row));
            var accounting = new ArrayList<>(rules);
            used.forEach((id,count) -> {
                var limit = limits.get(id);
                if (limit == null && previous.containsKey(id)) {
                    var old = previous.get(id);
                    accounting.add(new Rule(id,old.resourceKey(),old.selectors(),0,"REVOKED"));
                } else if (limit == null || count > limit && (limit != 0 || !previous.containsKey(id))) {
                    throw denied("目标额度低于现有用量：" + id);
                }
            });
            scope.setRulesJson(JSON.writeValueAsString(accounting));
            mapper.save(scope);
        });
    }

    public void reserve(String cluster, String namespace, String namespaceUid, String requestUid,
                        String podName, String podUid, boolean dryRun,
                        Function<List<Rule>,Map<String,Long>> resolve) {
        if (blank(requestUid) || blank(podUid) || blank(podName)) throw denied("缺少请求 UID、Pod UID 或 Pod 名称");
        tx.executeWithoutResult(status -> {
            var scope = mapper.lock(cluster,namespace);
            if (!matches(scope,namespaceUid)) throw denied("当前命名空间尚未配置 GPU 额度");
            var rules = rules(scope);
            var granted = grants(rules);
            var amounts = Map.copyOf(resolve.apply(granted));
            if (amounts.isEmpty()) return;
            var limits = limits(granted);
            var usage = sync(scope,!dryRun);
            approved(usage.totals(),rules);
            var existing = usage.claims().get(podUid);
            if (existing != null) {
                if (!podName.equals(existing.getPodName()) || !amounts.equals(readAmounts(existing))
                        || existing.getRequestUid() != null && !requestUid.equals(existing.getRequestUid()))
                    throw denied("Pod 身份或 GPU 预占内容不一致");
                return;
            }
            for (var claim : usage.claims().values())
                if (requestUid.equals(claim.getRequestUid())) throw denied("重复请求关联了不同的 Pod UID");
            amounts.forEach((id, count) -> {
                if (count <= 0 || !limits.containsKey(id)) throw denied("未获批的 GPU 规格或无效用量：" + id);
                long current = usage.totals().getOrDefault(id,0L);
                if (count > limits.get(id) - current) throw denied("GPU 规格额度不足：" + id + "，申请 " + count + " 张，已占 " + current + " 张，上限 " + limits.get(id) + " 张");
            });
            if (!dryRun) mapper.insert(claim(scope,podUid,podName,requestUid,amounts,false));
        });
    }

    public void reconcile(String cluster, String namespace, String namespaceUid) {
        tx.executeWithoutResult(status -> {
            var scope = mapper.lock(cluster,namespace);
            if (!matches(scope,namespaceUid)) return;
            String currentUid = inventory.namespaceUid(cluster,namespace);
            if (!namespaceUid.equals(currentUid)) {
                if (retireClaims(scope,currentUid)) mapper.remove(scope);
                return;
            }
            sync(scope,true);
        });
    }

    // Pod storage keys include the namespace name, not its UID. An outstanding write can outlive
    // namespace deletion. Keep the old scope as a fence until each such request has settled.
    private boolean retireClaims(GpuQuotaScope scope, String currentUid) {
        var claims = mapper.claims(scope);
        if (claims.stream().allMatch(GpuPodClaim::isObserved)) {
            claims.forEach(mapper::removeClaim);
            return true;
        }
        long cutoff = mapper.databaseTime().getTime() - maxCreateLifetimeMs;
        var visible = currentUid == null ? Set.of() :
                inventory.snapshot(scope.getClusterId(),scope.getNamespaceName(),currentUid).keySet();
        boolean complete = true;
        for (var claim : claims) {
            if (claim.isObserved() || visible.contains(claim.getPodUid()) || expired(claim,cutoff)) mapper.removeClaim(claim);
            else complete = false;
        }
        return complete;
    }

    private boolean expired(GpuPodClaim claim,long cutoff) {
        return maxCreateLifetimeMs > 0 && claim.getReservedAt().getTime() < cutoff;
    }

    private Usage sync(GpuQuotaScope scope, boolean write) {
        // Sample the shared DB clock BEFORE the consistent LIST, never after a slow network call.
        long cutoff = mapper.databaseTime().getTime() - maxCreateLifetimeMs;
        // 先按同一命名空间 UID 下的预占关联原规格。节点移除或换卡不能改变已有 Pod 的扣额。
        var claims = mapper.claims(scope);
        var bySpec = new HashMap<String,Rule>();
        for (var rule : rules(scope)) bySpec.put(rule.specId(),rule);
        var recorded = new HashMap<String,Rule>();
        for (var claim : claims) {
            var amounts = readAmounts(claim);
            if (amounts.size() != 1) continue;
            var rule = bySpec.get(amounts.keySet().iterator().next());
            if (rule != null) recorded.put(claim.getPodUid(),rule);
        }
        var live = inventory.snapshot(scope.getClusterId(),scope.getNamespaceName(),scope.getNamespaceUid(),recorded);
        Map<String,Long> totals = new HashMap<>();
        Map<String,GpuPodClaim> active = new HashMap<>();
        for (var claim : claims) {
            var pod = live.get(claim.getPodUid());
            if (pod == null) {
                if (claim.isObserved() || expired(claim,cutoff)) {
                    if (write) mapper.removeClaim(claim);
                    continue;
                }
                add(totals,readAmounts(claim));
            } else if (pod.terminal()) {
                if (write) mapper.removeClaim(claim);
                continue;
            } else {
                if (!pod.name().equals(claim.getPodName()) || !readAmounts(claim).equals(pod.amounts()))
                    throw denied("Pod 实际身份或资源与 GPU 预占不一致：" + pod.name());
                if (!claim.isObserved()) {
                    claim.setObserved(true);
                    if (write) mapper.observe(claim);
                }
                add(totals,pod.amounts());
            }
            active.put(claim.getPodUid(),claim);
        }
        for (var pod : live.values()) {
            if (pod.terminal() || pod.amounts().isEmpty() || active.containsKey(pod.uid())) continue;
            add(totals,pod.amounts());
            var baseline = claim(scope,pod.uid(),pod.name(),null,pod.amounts(),true);
            if (write) mapper.insert(baseline);
            active.put(pod.uid(),baseline);
        }
        return new Usage(totals,active);
    }

    private static List<Rule> grants(List<Rule> rows) {
        return rows.stream().filter(row -> !"REVOKED".equals(row.mode())).toList();
    }

    private static Map<String,Long> limits(List<Rule> rules) {
        Map<String,Long> limits = new HashMap<>();
        for (Rule rule : rules) {
            if (rule == null || blank(rule.specId()) || blank(rule.resourceKey()) || blank(rule.mode()) || rule.hard() < 0
                    || limits.putIfAbsent(rule.specId(),rule.hard()) != null) throw denied("GPU 规格行无效或重复");
        }
        return limits;
    }

    private static void approved(Map<String,Long> used, List<Rule> rules) {
        if (!limits(rules).keySet().containsAll(used.keySet())) throw denied("存量 Pod 包含未获批的 GPU 规格");
    }

    private static void add(Map<String,Long> totals, Map<String,Long> amounts) {
        amounts.forEach((id,count) -> {
            if (count == null || count <= 0) throw denied("无法核对 GPU 卡数：" + id);
            totals.merge(id,count,Math::addExact);
        });
    }

    private static GpuPodClaim claim(GpuQuotaScope scope,String podUid,String podName,String requestUid,
                                     Map<String,Long> amounts, boolean observed) {
        var claim = new GpuPodClaim();
        claim.setClusterId(scope.getClusterId());
        claim.setNamespaceName(scope.getNamespaceName());
        claim.setPodUid(podUid);
        claim.setPodName(podName);
        claim.setRequestUid(requestUid);
        claim.setAmountsJson(JSON.writeValueAsString(amounts));
        claim.setObserved(observed);
        return claim;
    }

    private static List<Rule> rules(GpuQuotaScope scope) { return JSON.readValue(scope.getRulesJson(),RULES); }
    private static Map<String,Long> readAmounts(GpuPodClaim claim) { return JSON.readValue(claim.getAmountsJson(),AMOUNTS); }
    private static boolean matches(GpuQuotaScope scope,String uid) { return scope != null && scope.getNamespaceUid().equals(uid); }
    private static boolean blank(String value) { return value == null || value.isBlank(); }
    private static IllegalArgumentException denied(String reason) { return new IllegalArgumentException(reason); }
}
