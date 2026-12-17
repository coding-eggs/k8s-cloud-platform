package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.WebhookClientConfig;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfigurationBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import io.fabric8.kubernetes.client.RequestConfigBuilder;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.net.SocketTimeoutException;
import java.util.Objects;
import java.util.concurrent.TimeoutException;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class GpuQuotaWebhookRegistration {
    public static final String PROBE_PREFIX = "gpu-quota-probe-";
    public static final String PROBE_MESSAGE = "gpu quota admission probe ";
    private static final int WEBHOOK_TIMEOUT_SECONDS = 10;
    private static final String HOOK = "gpu-quota.platform.coding.com";
    private static final String OWNER = "app.kubernetes.io/managed-by";
    private static final String MANAGER = "platform-gpu-quota";
    private final KubernetesClientFactory clients;
    private final GpuQuotaWebhookProperties settings;
    private final GpuQuotaWebhookSources sources;
    @org.springframework.beans.factory.annotation.Autowired
    private GpuAdmissionGateway gateway;

    // Unknown administrator-bound device keys may use any domain. Inspect old and new objects so
    // resource removal also follows admission. The default scheduler is trusted to enforce selectors.
    private static final String DEVICE_KEY = "k.contains('/') && !(k == 'gpu-probe.platform.invalid/unapproved'"
            + " && request.operation == 'CREATE' && has(request.dryRun) && request.dryRun"
            + " && has(object.metadata.generateName) && object.metadata.generateName == 'gpu-guard-probe-')";

    private static String extendedResources(String resources) {
        return "(has(" + resources + ".limits) && " + resources + ".limits.exists(k, " + DEVICE_KEY + ")) || "
                + "(has(" + resources + ".requests) && " + resources + ".requests.exists(k, " + DEVICE_KEY + ")) || "
                + "(has(" + resources + ".claims) && size(" + resources + ".claims) > 0)";
    }

    static final String MATCH = "((has(request.subResource) && request.subResource == 'binding') || request.resource.resource == 'bindings')"
            + " ? request.userInfo.username != 'system:kube-scheduler' : "
            + "[object, oldObject].exists(p, p != null && ("
            + "(has(p.spec.resourceClaims) && size(p.spec.resourceClaims) > 0) || "
            + "(has(p.spec.overhead) && p.spec.overhead.exists(k, k.contains('/'))) || "
            + "(has(p.spec.resources) && (" + extendedResources("p.spec.resources") + ")) || "
            + "(p.spec.containers + (has(p.spec.initContainers) ? p.spec.initContainers : [])"
            + " + (has(p.spec.ephemeralContainers) ? p.spec.ephemeralContainers : []))"
            + ".exists(c, has(c.resources) && (" + extendedResources("c.resources") + "))))";

    public void install(String cluster, String namespace, String expectedUid) {
        var client = clients.getAdminClient(cluster);
        if (settings.useGateway(cluster)) {
            checkNamespace(client, namespace, expectedUid);
            try {
                gateway.install(cluster, endpoint -> {
                    checkNamespace(client, namespace, expectedUid);
                    register(client, namespace, desired(namespace, expectedUid, endpoint), true);
                });
            } catch (KubernetesClientException e) {
                // Kubernetes 错误可能含完整请求 URL，不能写入用户提示或操作日志。
                throw new IllegalStateException("GPU 网关准入注册失败，请检查 Calico、Istio 及 API Server 回调连通性，状态码 " + e.getCode());
            }
        } else {
            var expected = owned(client, cluster, namespace, expectedUid);
            sources.addresses(cluster);
            register(client, namespace, expected, false);
        }
    }

    private static void register(KubernetesClient client, String namespace, ValidatingWebhookConfiguration expected,
                                 boolean managedGateway) {
        var existing = client.resource(expected).get();
        var staged = probeOnly(expected);
        if (existing == null) {
            // A wrong SAN, CA or source address must not block live Pods on first enable.
            try {
                existing = client.resource(staged).create();
            } catch (KubernetesClientException e) {
                if (e.getCode() != 409) throw e;
                existing = client.resource(expected).get();
                if (!matches(staged, existing) && !matches(expected, existing)) throw e;
            }
        }
        if (!matches(expected, existing)) {
            if (!sameOwner(expected, existing)) {
                throw new IllegalStateException("同名 GPU 准入配置已被其他管理器占用");
            }
            if (isProbeOnly(existing)) {
                if (!matches(staged, existing)) existing = replace(client, staged, existing);
                if (!matches(staged, existing)) throw new IllegalStateException("集群未保存 GPU 准入探针规则");
                probe(client, namespace, staged.getWebhooks().getFirst().getName(), managedGateway);
            }
            replace(client, expected, existing);
        }
        if (!matches(expected, client.resource(expected).get())) {
            throw new IllegalStateException("目标集群未保存完整的 GPU 准入匹配规则");
        }
        probe(client, namespace, expected.getWebhooks().getFirst().getName());
    }

    /** 只迁移仍归原命名空间 UID 的托管规则，保留探针阶段及所有准入约束。 */
    static void moveEndpoint(KubernetesClient client, ValidatingWebhookConfiguration existing, WebhookClientConfig next) {
        var meta = existing.getMetadata();
        if (meta == null || meta.getOwnerReferences() == null || meta.getOwnerReferences().size() != 1
                || meta.getResourceVersion() == null || existing.getWebhooks().size() != 1)
            throw new IllegalStateException("无法确认 GPU 准入配置归属");
        var owner = meta.getOwnerReferences().getFirst();
        var current = existing.getWebhooks().getFirst().getClientConfig();
        var expected = desired(owner.getName(), owner.getUid(), current);
        if (isProbeOnly(existing)) expected = probeOnly(expected);
        if (!expected.getMetadata().getName().equals(meta.getName()) || !matches(expected, existing)
                || current.getUrl() == null || current.getService() != null)
            throw new IllegalStateException("GPU 准入规则或归属已变化，保留原配置");
        var oldUrl = java.net.URI.create(current.getUrl());
        var newUrl = java.net.URI.create(next.getUrl());
        if (!"https".equals(oldUrl.getScheme()) || oldUrl.getPort() < 1 || oldUrl.getUserInfo() != null
                || !newUrl.getRawPath().equals(oldUrl.getRawPath()) || !newUrl.getHost().equals(oldUrl.getHost())
                || oldUrl.getRawQuery() != null || oldUrl.getRawFragment() != null)
            throw new IllegalStateException("仅允许更新原 GPU 准入地址的端口");
        checkNamespace(client, owner.getName(), owner.getUid());
        var updated = new ValidatingWebhookConfigurationBuilder(existing).editFirstWebhook()
                .withClientConfig(next).endWebhook().build();
        if (!matches(updated, existing)) replace(client, updated, existing);
        if (!matches(updated, client.resource(updated).get()))
            throw new IllegalStateException("目标集群尚未保存新的 GPU 回调地址");
        probe(client, owner.getName(), updated.getWebhooks().getFirst().getName(), true);
    }

    private static ValidatingWebhookConfiguration replace(KubernetesClient client,
            ValidatingWebhookConfiguration desired, ValidatingWebhookConfiguration current) {
        desired.getMetadata().setResourceVersion(current.getMetadata().getResourceVersion());
        return client.resource(desired).lockResourceVersion().update();
    }

    private static ValidatingWebhookConfiguration probeOnly(ValidatingWebhookConfiguration desired) {
        return new ValidatingWebhookConfigurationBuilder(desired).editFirstWebhook()
                .withName("probe." + desired.getWebhooks().getFirst().getName())
                .addNewMatchCondition().withName("registration-probe")
                .withExpression("request.operation == 'CREATE' && has(request.dryRun) && request.dryRun"
                        + " && has(object.metadata.name) && object.metadata.name.startsWith('" + PROBE_PREFIX + "')")
                .endMatchCondition().endWebhook().build();
    }

    private static boolean isProbeOnly(ValidatingWebhookConfiguration config) {
        return config.getWebhooks().size() == 1
                && config.getWebhooks().getFirst().getName().startsWith("probe.");
    }

    /** Preflight registration permissions and API support. Only install() verifies the real target callback. */
    public boolean canRegister(String cluster) {
        try {
            boolean managed = settings.useGateway(cluster);
            if (!managed) sources.addresses(cluster);
            var expected = desired("gpu-quota-preflight", UUID.randomUUID().toString(),
                    managed ? gateway.preview(cluster) : settings.clientConfig(cluster));
            var result = clients.getAdminClient(cluster).resource(expected).dryRun().create();
            return matches(expected,result);
        } catch (RuntimeException e) {
            return false;
        }
    }

    public boolean verified(String cluster, String namespace, String expectedUid) {
        try {
            var client = clients.getAdminClient(cluster);
            var expected = owned(client, cluster, namespace, expectedUid);
            if (!matches(expected, client.resource(expected).get())) return false;
            probe(client, namespace, expected.getWebhooks().getFirst().getName());
            return true;
        } catch (RuntimeException e) {
            log.debug("GPU quota webhook verification failed in {}/{}: {}", cluster, namespace, e.getClass().getSimpleName());
            return false;
        }
    }

    private ValidatingWebhookConfiguration owned(KubernetesClient client, String cluster, String namespace, String expectedUid) {
        checkNamespace(client, namespace, expectedUid);
        return desired(cluster, namespace, expectedUid);
    }

    private static void checkNamespace(KubernetesClient client, String namespace, String expectedUid) {
        var ns = client.namespaces().withName(namespace).get();
        if (ns == null || ns.getMetadata().getDeletionTimestamp() != null || ns.getMetadata().getUid() == null)
            throw new IllegalStateException("目标命名空间不存在或正在删除");
        if (!ns.getMetadata().getUid().equals(expectedUid)) throw new IllegalStateException("命名空间 UID 已变更，请刷新后重试");
    }

    ValidatingWebhookConfiguration desired(String cluster, String namespace, String uid) {
        var endpoint = settings.useGateway(cluster) ? gateway.current(cluster) : settings.clientConfig(cluster);
        return desired(namespace, uid, endpoint);
    }

    static ValidatingWebhookConfiguration desired(String namespace, String uid, WebhookClientConfig endpoint) {
        if (namespace == null || namespace.length() > 63 || !namespace.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?"))
            throw new IllegalArgumentException("无效的命名空间名称");
        return new ValidatingWebhookConfigurationBuilder()
                .withNewMetadata().withName(MANAGER + "." + uid).addToLabels(OWNER, MANAGER)
                .withOwnerReferences(new OwnerReferenceBuilder().withApiVersion("v1").withKind("Namespace")
                        .withName(namespace).withUid(uid).build()).endMetadata()
                .addNewWebhook().withName(uid + "." + HOOK)
                .withAdmissionReviewVersions("v1").withMatchPolicy("Equivalent").withFailurePolicy("Fail")
                .withSideEffects("NoneOnDryRun").withTimeoutSeconds(WEBHOOK_TIMEOUT_SECONDS)
                .withObjectSelector(new LabelSelectorBuilder().build())
                .withNamespaceSelector(new LabelSelectorBuilder().addToMatchLabels("kubernetes.io/metadata.name", namespace).build())
                .withClientConfig(endpoint)
                .addNewRule().withApiGroups("").withApiVersions("v1").withScope("Namespaced")
                .withOperations("CREATE", "UPDATE")
                .withResources("pods", "pods/resize", "pods/ephemeralcontainers", "pods/binding", "bindings").endRule()
                .addNewMatchCondition().withName("device-or-binding").withExpression(MATCH).endMatchCondition()
                .endWebhook().build();
    }

    private ValidatingWebhookConfiguration installed(String cluster, String namespace, String uid) {
        var client = clients.getAdminClient(cluster);
        var actual = client.admissionRegistration().v1().validatingWebhookConfigurations()
                .withName(MANAGER + "." + uid).get();
        if (actual != null && !sameOwner(desired(namespace, uid, new WebhookClientConfig()), actual))
            throw new IllegalStateException("同名 GPU 准入配置归属异常，禁止操作");
        return actual;
    }

    record State(boolean installed, String endpoint, String policy) {}

    State state(String cluster, String namespace, String uid) {
        try {
            var actual = installed(cluster, namespace, uid);
            if (actual == null) return new State(false, null, null);
            for (var hook : actual.getWebhooks()) {
                String url = hook.getClientConfig().getUrl();
                if (url == null) continue;
                var uri = java.net.URI.create(url);
                if ("https".equals(uri.getScheme()) && uri.getHost() != null && uri.getPort() > 0
                        && uri.getPath().startsWith(GpuAdmissionRoute.PATH + "gw-")) {
                    return new State(true, "https://" + uri.getHost() + ":" + uri.getPort(), gateway.policy());
                }
            }
            return new State(true, null, null);
        } catch (RuntimeException e) {
            return new State(false, null, null);
        }
    }

    public void uninstall(String cluster, String namespace, String uid) {
        var client = clients.getAdminClient(cluster);
        checkNamespace(client,namespace,uid);
        var actual = installed(cluster, namespace, uid);
        if (actual != null) {
            client.resource(actual).lockResourceVersion().delete();
            if (client.resource(actual).get() != null) throw new IllegalStateException("等待集群删除 GPU 准入规则");
        }
        try {
            gateway.cleanupIfUnused(cluster);
        } catch (RuntimeException e) {
            // 集群侧删除已成功，不能回滚额度状态。保留入口引用，交给后续对账重试。
            log.warn("GPU 共享入口成员等待下次清理，集群 {}，原因类型 {}", cluster, e.getClass().getSimpleName());
        }
    }

    void policyCheckpoint() { gateway.policyCheckpoint(); }

    void reconcileGateways() { gateway.reconcile(); }

    static boolean matches(ValidatingWebhookConfiguration desired, ValidatingWebhookConfiguration actual) {
        return sameOwner(desired, actual) && Objects.equals(desired.getWebhooks(), actual.getWebhooks());
    }

    private static boolean sameOwner(ValidatingWebhookConfiguration desired, ValidatingWebhookConfiguration actual) {
        return actual != null && actual.getMetadata().getDeletionTimestamp() == null
                && MANAGER.equals(actual.getMetadata().getLabels().get(OWNER))
                && Objects.equals(desired.getMetadata().getOwnerReferences(), actual.getMetadata().getOwnerReferences());
    }

    static boolean confirmsProbe(KubernetesClientException refusal, String hookName, String name) {
        String expected = "admission webhook \"" + hookName + "\" denied the request: " + PROBE_MESSAGE + name;
        return refusal.getCode() == 403 && refusal.getStatus() != null && refusal.getStatus().getMessage() != null
                && refusal.getStatus().getMessage().contains(expected);
    }

    // 给 API Server 留出返回 Webhook 超时详情的时间，避免客户端在同一秒取消 dry-run。
    // Fabric8 的请求视图共享底层连接，不修改或关闭集群公共客户端。
    static KubernetesClient probeClient(KubernetesClient client) {
        var current = client.getConfiguration().getRequestConfig();
        int minTimeout = (WEBHOOK_TIMEOUT_SECONDS + 5) * 1000;
        if (current.getRequestTimeout() != null && current.getRequestTimeout() >= minTimeout) return client;
        var scoped = new RequestConfigBuilder(current).withRequestTimeout(minTimeout).build();
        return client.newClient(scoped).adapt(KubernetesClient.class);
    }

    private static boolean probeTimedOut(KubernetesClientException error) {
        if (error.getCode() == 408 || error.getCode() == 504) return true;
        if (error.getCode() > 0 && error.getCode() < 500) return false;
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof SocketTimeoutException) return true;
            String message = cause.getMessage();
            if (message != null && (message.contains("The timeout period of") || message.contains("context deadline exceeded")))
                return true;
        }
        return false;
    }

    private static void probe(KubernetesClient client, String namespace, String hookName) {
        probe(client, namespace, hookName, false);
    }

    private static void probe(KubernetesClient client, String namespace, String hookName, boolean publishingGateway) {
        String name = PROBE_PREFIX + UUID.randomUUID();
        var pod = new PodBuilder().withNewMetadata().withNamespace(namespace).withName(name).endMetadata()
                .withNewSpec().withNewSecurityContext().withRunAsNonRoot(true)
                .withNewSeccompProfile().withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewContainer().withName("probe").withImage("registry.k8s.io/pause:3.10")
                .withNewSecurityContext().withAllowPrivilegeEscalation(false)
                .withNewCapabilities().withDrop("ALL").endCapabilities().endSecurityContext()
                .withNewResources().addToLimits("nvidia.com/gpu", new Quantity("1"))
                .addToLimits("cpu", new Quantity("10m")).addToLimits("memory", new Quantity("8Mi"))
                .endResources().endContainer().endSpec().build();
        // 首次下发允许短暂的网关传播延迟。正式回调的授权错误直接返回。
        var probeClient = probeClient(client);
        int attempts = publishingGateway ? 7 : 4;
        boolean retriedTimeout = false;
        for (int attempt = 0; attempt < attempts; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep((publishingGateway ? 350L : 150L) * attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("GPU 准入核验被中断", e);
                }
            }
            try {
                probeClient.resource(pod).dryRun().create();
            } catch (KubernetesClientException e) {
                if (confirmsProbe(e, hookName, name)) return;
                if (!confirmsProbe(e, "probe." + hookName, name)) {
                    // Istio 首次发布可能稍晚于 Webhook 注册。正式策略只在探针已验证后启用。
                    if (probeTimedOut(e)) {
                        if (publishingGateway && !retriedTimeout && attempt + 1 < attempts) {
                            retriedTimeout = true;
                            continue;
                        }
                        throw new IllegalStateException("GPU 准入探针等待回调超时。请确认 API Server 能访问回调地址，待网关就绪后重试核验。");
                    }
                    if (publishingGateway && attempt + 1 < attempts && e.getCode() >= 500) continue;
                    String detail = e.getMessage() != null && e.getMessage().contains("/admission/gpu/gw-")
                            ? "请检查入口 DNS、证书、控制面来源和 Istio 路由" : e.getMessage();
                    throw new IllegalStateException("GPU 准入探针未收到目标 webhook 的挑战应答：" + detail);
                }
            }
        }
        throw new IllegalStateException("GPU 准入规则尚未生效，请检查注册是否已传播");
    }
}
