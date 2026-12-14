package com.coding.k8sserver.services;

import com.coding.k8score.factory.KubernetesClientFactory;
import com.coding.k8sserver.configs.GpuQuotaWebhookProperties;
import io.fabric8.kubernetes.api.model.LabelSelectorBuilder;
import io.fabric8.kubernetes.api.model.PodBuilder;
import io.fabric8.kubernetes.api.model.OwnerReferenceBuilder;
import io.fabric8.kubernetes.api.model.Quantity;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfiguration;
import io.fabric8.kubernetes.api.model.admissionregistration.v1.ValidatingWebhookConfigurationBuilder;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.Objects;
import java.util.UUID;

@Service
@Slf4j
@RequiredArgsConstructor
public class GpuQuotaWebhookRegistration {
    public static final String PROBE_PREFIX = "gpu-quota-probe-";
    public static final String PROBE_MESSAGE = "gpu quota admission probe ";
    private static final String HOOK = "gpu-quota.platform.coding.com";
    private static final String OWNER = "app.kubernetes.io/managed-by";
    private static final String MANAGER = "platform-gpu-quota";
    private final KubernetesClientFactory clients;
    private final GpuQuotaWebhookProperties settings;
    private final GpuQuotaWebhookSources sources;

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
        var expected = owned(client, cluster, namespace, expectedUid);
        sources.addresses(cluster);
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
                probe(client, namespace, staged.getWebhooks().getFirst().getName());
            }
            replace(client, expected, existing);
        }
        if (!matches(expected, client.resource(expected).get())) {
            throw new IllegalStateException("目标集群未保存完整的 GPU 准入匹配规则");
        }
        probe(client, namespace, expected.getWebhooks().getFirst().getName());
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
            var expected = desired(cluster,"gpu-quota-preflight",UUID.randomUUID().toString());
            sources.addresses(cluster);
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
            log.debug("GPU quota webhook verification failed in {}/{}: {}", cluster, namespace, e.getMessage());
            return false;
        }
    }

    private ValidatingWebhookConfiguration owned(KubernetesClient client, String cluster, String namespace, String expectedUid) {
        var ns = client.namespaces().withName(namespace).get();
        if (ns == null || ns.getMetadata().getDeletionTimestamp() != null || ns.getMetadata().getUid() == null)
            throw new IllegalStateException("目标命名空间不存在或正在删除");
        if (!ns.getMetadata().getUid().equals(expectedUid)) throw new IllegalStateException("命名空间 UID 已变更，请刷新后重试");
        return desired(cluster, namespace, expectedUid);
    }

    ValidatingWebhookConfiguration desired(String cluster, String namespace, String uid) {
        if (namespace == null || namespace.length() > 63 || !namespace.matches("[a-z0-9]([-a-z0-9]*[a-z0-9])?"))
            throw new IllegalArgumentException("无效的命名空间名称");
        return new ValidatingWebhookConfigurationBuilder()
                .withNewMetadata().withName(MANAGER + "." + uid).addToLabels(OWNER, MANAGER)
                .withOwnerReferences(new OwnerReferenceBuilder().withApiVersion("v1").withKind("Namespace")
                        .withName(namespace).withUid(uid).build()).endMetadata()
                .addNewWebhook().withName(uid + "." + HOOK)
                .withAdmissionReviewVersions("v1").withMatchPolicy("Equivalent").withFailurePolicy("Fail")
                .withSideEffects("NoneOnDryRun").withTimeoutSeconds(10)
                .withObjectSelector(new LabelSelectorBuilder().build())
                .withNamespaceSelector(new LabelSelectorBuilder().addToMatchLabels("kubernetes.io/metadata.name", namespace).build())
                .withClientConfig(settings.clientConfig(cluster))
                .addNewRule().withApiGroups("").withApiVersions("v1").withScope("Namespaced")
                .withOperations("CREATE", "UPDATE")
                .withResources("pods", "pods/resize", "pods/ephemeralcontainers", "pods/binding", "bindings").endRule()
                .addNewMatchCondition().withName("device-or-binding").withExpression(MATCH).endMatchCondition()
                .endWebhook().build();
    }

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

    private static void probe(KubernetesClient client, String namespace, String hookName) {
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
        // Only retry stale registration observations. Auth, RBAC and TLS failures are definitive.
        for (int attempt = 0; attempt < 4; attempt++) {
            if (attempt > 0) {
                try {
                    Thread.sleep(150L * attempt);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("GPU 准入核验被中断", e);
                }
            }
            try {
                client.resource(pod).dryRun().create();
            } catch (KubernetesClientException e) {
                if (confirmsProbe(e, hookName, name)) return;
                if (!confirmsProbe(e, "probe." + hookName, name))
                    throw new IllegalStateException("GPU 准入探针未收到目标 webhook 的挑战应答：" + e.getMessage(), e);
            }
        }
        throw new IllegalStateException("GPU 准入规则尚未生效，请检查注册是否已传播");
    }
}
