package com.coding.k8sserver.services;

import com.coding.common.models.k8s.dto.GpuAdmissionDTO.*;
import com.coding.data.mapper.k8s.GpuQuotaPolicyMapper;
import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.util.*;

@Service
@RequiredArgsConstructor
public class GpuAdmissionOverview {
    private final GpuAdmissionPorts ports;
    private final GpuAdmissionRoute routes;
    private final GpuAdmissionGateway gateway;
    private final GpuQuotaPolicyMapper policies;
    private final KubernetesClientFactory clients;
    private final GpuQuotaWebhookProperties settings;

    public Entry entry() {
        try {
            var members = ports.active();
            var b = members.isEmpty() ? ports.preview("overview")
                    : ports.published(ports.binding(members.getFirst(), members.getFirst().getTargetId()));
            if (b != null) {
                GpuAdmissionPorts.verify(b);
                return new Entry(routes.target(b).tls().hostname(), b.port());
            }
        } catch (RuntimeException unavailable) {
            // 不能用成员表中可能过期的端口代替实际监听。
        }
        return new Entry(null, null);
    }

    public Inspection inspect(String cluster) {
        GpuAdmissionPorts.validateId(cluster);
        try {
            var required = new LinkedHashMap<String,String>();
            for (var policy : policies.forCluster(cluster)) {
                if (GpuQuotaManagement.requiresAdmission(policy))
                    required.put(policy.getNamespaceUid(), policy.getNamespaceName());
            }
            var member = ports.active().stream().anyMatch(m -> cluster.equals(m.getTargetId()));
            var hooks = clients.getAdminClient(cluster).admissionRegistration().v1()
                    .validatingWebhookConfigurations().withLabel("app.kubernetes.io/managed-by","platform-gpu-quota")
                    .list().getItems();
            var rows = new ArrayList<Hook>();
            for (var item : hooks) {
                var row = describe(item, member, settings.useGateway(cluster));
                if (row != null) {
                    rows.add(row);
                    required.remove(item.getMetadata().getOwnerReferences().getFirst().getUid());
                }
            }
            for (String ns : required.values()) rows.add(new Hook(ns,null,null,null,null,null,"MISSING"));
            if (rows.isEmpty() && member) rows.add(new Hook(null,null,null,null,null,null,"MISSING"));
            return new Inspection(rows,null);
        } catch (KubernetesClientException e) {
            return new Inspection(List.of(), e.getCode() == 403 ? "无权读取集群准入配置" : "集群 API 请求失败，请检查连接和权限");
        } catch (RuntimeException e) {
            return new Inspection(List.of(), "无法查询 GPU 准入，请检查集群状态和配置");
        }
    }

    static Hook describe(ValidatingWebhookConfiguration item, boolean registered, boolean gateway) {
        var meta = item.getMetadata();
        if (meta == null || meta.getOwnerReferences().size() != 1 || item.getWebhooks().size() != 1) return null;
        var owner = meta.getOwnerReferences().getFirst();
        if (!"Namespace".equals(owner.getKind()) || owner.getUid() == null
                || !("platform-gpu-quota." + owner.getUid()).equals(meta.getName())) return null;
        var hook = item.getWebhooks().getFirst();
        var config = hook.getClientConfig();
        String host = null;
        Integer port = null;
        String state = "INVALID";
        if (config != null && GpuQuotaWebhookRegistration.matches(
                GpuQuotaWebhookRegistration.desired(owner.getName(), owner.getUid(), config), item)) {
            if (!gateway) state = "DIRECT";
            else if (config.getUrl() != null && config.getService() == null) {
                try {
                    var url = URI.create(config.getUrl());
                    if ("https".equals(url.getScheme()) && url.getHost() != null && url.getPort() > 0
                            && url.getRawQuery() == null && url.getRawFragment() == null && url.getUserInfo() == null
                            && url.getRawPath().matches(GpuAdmissionRoute.PATH + GpuAdmissionRoute.KEY)) {
                        host = url.getHost();
                        port = url.getPort();
                        state = registered ? "MANAGED" : "ORPHAN";
                    }
                } catch (IllegalArgumentException invalidUrl) {
                    // 禁止将包含随机路径的 URL 和解析异常返回页面。
                }
            }
        }
        return new Hook(owner.getName(),meta.getName(),hook.getName(),meta.getUid(),host,port,state);
    }

    public Sync sync(String cluster) {
        GpuAdmissionPorts.validateId(cluster);
        try {
            return gateway.sync(cluster);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("同步未完成，请检查入口、集群连接和规则归属，或稍后刷新重试");
        }
    }
}
