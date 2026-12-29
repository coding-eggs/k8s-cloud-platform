package com.coding.k8sserver.services;

import com.coding.common.exception.BusinessValidationException;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota;
import com.coding.common.models.k8s.dto.GpuNamespaceQuota.*;
import com.coding.common.models.k8s.dto.GpuRequestOptions;
import com.coding.common.models.k8s.gpu.GpuCapacity;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8score.operations.core.*;
import io.fabric8.kubernetes.api.model.Namespace;
import io.fabric8.kubernetes.api.model.ResourceQuota;
import io.fabric8.kubernetes.client.KubernetesClient;
import java.math.BigDecimal;
import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 读取和应用 GPU 配额，并提供可选的设备配置。 */
@Service
@RequiredArgsConstructor
public class GpuQuotaManagement {
    private final KubernetesClientFactory clients;
    /**
     * 绑定命名空间名称、UID 和访问客户端的配额目标。
     *
     * @param ns 命名空间名称
     * @param uid 命名空间 UID
     * @param client 操作目标集群的客户端
     */
    private record Target(String ns, String uid, KubernetesClient client) {}

    private Target target(String cluster,String ns) {
        if (cluster == null || cluster.isBlank() || ns == null || ns.length() > 63
                || !ns.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?")) {
            throw invalid("请选择集群和命名空间");
        }
        KubernetesClient client = clients.getAdminClient(cluster);
        Namespace current = client.namespaces().withName(ns).get();
        if (current == null || current.getMetadata().getUid() == null || current.getMetadata().getDeletionTimestamp() != null) {
            throw invalid("命名空间不存在或正在删除");
        }
        return new Target(ns, current.getMetadata().getUid(), client);
    }

    private static final String KEY = "requests." + DraInventory.PREFIX;
    private static IllegalArgumentException invalid(String reason) { return new BusinessValidationException(reason); }

    private static long revision(ResourceQuota live) {
        if (live == null) {
            return 0;
        }
        if (!GpuNativeQuota.isDedicated(live)) {
            throw invalid("同名 ResourceQuota 不属于平台 DRA 配额");
        }
        return Long.parseLong(live.getMetadata().getAnnotations().getOrDefault(GpuNativeQuota.REVISION,"0"));
    }

    private static Map<String,Long> limits(ResourceQuota live) {
        TreeMap<String, Long> hard = new TreeMap<String,Long>();
        if (live != null) {
            live.getSpec().getHard().forEach((key,q) -> hard.put(key,q.getNumericalAmount().longValueExact()));
        }
        return hard;
    }

    /** 将申请的 GPU 配额写入目标范围。 */
    public View apply(Change change) {
        // 先读取当前命名空间 UID，防止将旧页面的配额申请写入同名新空间。
        Target t = target(change.clusterId(),change.namespace());
        // 从线上读取平台约定的 ResourceQuota，后续校验和写入使用同一份旧对象。
        ResourceQuota live = GpuNativeQuota.read(t.client,t.ns);
        // 同名配额必须由平台专用标识确认归属，未创建时版本按零处理。
        long revision = revision(live);
        if (!t.uid.equals(change.namespaceUid()) || !Objects.equals(change.revision(),revision)) {
            throw invalid("命名空间或配额版本已变化，请刷新");
        }
        // 按本次观察到的 GPU 供给检查申请的规格和容量。
        GpuQuotaRules rules = GpuQuotaRules.observe(t.client);
        Map<String, Long> hard = limits(live);
        Map<String, BigDecimal> requested = change.limits() == null ? Map.<String,BigDecimal>of() : change.limits();
        if (change.revoke() != null) {
            for (String id : change.revoke()) {
                if (!hard.containsKey(KEY + id) || requested.containsKey(id)) {
                    throw invalid("撤销规格无效 " + id);
                }
                // 撤销将原规格上限设为零，保留该规格的限制项。
                hard.put(KEY + id,0L);
            }
        }
        for (Map.Entry<String, BigDecimal> entry : requested.entrySet()) {
            String id = entry.getKey();
            BigDecimal value = entry.getValue();
            if (!rules.ids().contains(id) || value == null || value.signum()<0 || value.stripTrailingZeros().scale()>0
                    || value.compareTo(BigDecimal.valueOf(Integer.MAX_VALUE))>0) {
                throw invalid("需选择已发现的 DRA 规格并填写非负整数张数");
            }
            long target = value.longValueExact();
            // 修复 DeviceClass 时可原样重放旧上限，容量下降不改写已生效的配额。
            if (!Objects.equals(hard.get(KEY + id), target)) {
                // 只校验发生变化的上限，按规格对应的集群可分配卡数判断。
                GpuCapacity.checkLimit(id, target, rules.allocatable(id));
            }
            hard.put(KEY + id, target);
        }
        if (hard.isEmpty()) {
            throw invalid("请选择 GPU 规格");
        }
        for (String id : requested.keySet()) {
            // 对本次明确申请的规格逐项核验或补建 DeviceClass，即使额度未变也执行。
            rules.ensureClass(t.client,id);
        }
        if (!hard.equals(limits(live))) {
            // 只在限制项有变化时提交配额，携带原对象和本次核实的空间 UID。
            GpuNativeQuota.apply(t.client,t.ns,t.uid,hard,live);
        }
        // 重新读取配额状态，写入成功后仍可能处于等待生效状态。
        return view(t,rules);
    }

    /** 读取当前 GPU 配额。 */
    public View read(Query query) {
        Target t = target(query.clusterId(),query.namespace());
        // 独立查询时重新观测供给，配额状态与规格说明使用同一套规则。
        return view(t,GpuQuotaRules.observe(t.client));
    }

    /** 调用方已获取供给快照时复用其规则，命名空间和配额仍从集群读取。 */
    View read(Query query,GpuQuotaRules rules) { return view(target(query.clusterId(),query.namespace()),rules); }

    private static View view(Target t,GpuQuotaRules rules) {
        ResourceQuota live = GpuNativeQuota.read(t.client,t.ns);
        // 先核对同名配额归属并取得版本，避免把外部资源当作平台额度。
        long revision = revision(live);
        Map<String, Long> hard = limits(live);
        // 合并当前发现的规格和已有额度中的规格，供给消失后仍显示存量限制。
        TreeSet<String> ids = new TreeSet<>(rules.ids());
        hard.keySet().forEach(key -> ids.add(key.substring(KEY.length())));
        // 将实际状态与目标限制、命名空间 UID 一起核对，未生效时不展示剩余额度。
        boolean ready = live == null || GpuNativeQuota.effective(live,t.ns,t.uid,hard);
        Map<String, GpuQuotaRules.QuotaSpec> specs = rules.describe(t.client, ids);
        ArrayList<GpuNamespaceQuota.Row> rows = new ArrayList<Row>();
        for (String id : ids) {
            String key = DraInventory.PREFIX + id;
            Long limit = hard.get(KEY + id);
            Long used = GpuNativeQuota.used(live,key);
            GpuQuotaRules.QuotaSpec spec = specs.get(id);
            rows.add(new Row(id,key,mode(spec.state(), limit),limit,used,
                    ready && limit != null && used != null ? Math.max(0,limit-used) : null,
                    rules.allocatable(id),spec.product(),spec.nominalGb()));
        }
        return new View(t.uid,revision,live == null ? "UNMANAGED" : ready ? "EFFECTIVE" : "PENDING",
                ready ? null : "等待 Kubernetes 更新 ResourceQuota 状态",rows);
    }

    private static String mode(String state, Long limit) {
        if ("READY".equals(state) || "CLASS_MISSING".equals(state) && (limit == null || limit == 0)) {
            return "DRA";
        }
        return state;
    }

    /** 提供 GPU 配额可选的设备规格。 */
    public GpuRequestOptions options(Query query) {
        KubernetesClient client = clients.getAdminClient(query.clusterId());
        // 此接口也用于提交、审批和重试，读取当前供给，避免沿用预览时的缓存。
        GpuQuotaRules rules = GpuQuotaRules.observe(client);
        View view;
        if (query.namespace() == null) {
            // 尚未指定命名空间时只展示集群发现的规格，配额和已用量留空。
            Map<String, GpuQuotaRules.QuotaSpec> specs = rules.describe(client, rules.ids());
            view = new View(null,0,"NEW",null,rules.ids().stream()
                    .map(id -> new Row(id,DraInventory.PREFIX+id,mode(specs.get(id).state(),null),null,null,null,
                            rules.allocatable(id),rules.product(id),rules.nominalGb(id))).toList());
        } else {
            view = read(query,rules);
        }
        return new GpuRequestOptions(view.namespaceUid(),view.revision(),view.state(),view.rows().stream()
                .map(row -> new GpuRequestOptions.Option(row.specId(),row.product(),row.nominalGb(),
                        row.resourceKey(),row.mode(),row.hard(),row.used(),row.remaining(),row.allocatable())).toList());
    }
}
