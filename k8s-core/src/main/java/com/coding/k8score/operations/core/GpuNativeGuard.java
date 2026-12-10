package com.coding.k8score.operations.core;

import io.fabric8.kubernetes.api.model.*;
import io.fabric8.kubernetes.client.KubernetesClient;
import io.fabric8.kubernetes.client.KubernetesClientException;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.stream.Collectors;

/** Per-namespace admissionregistration/v1 policies. Native keys require no network callback. */
public final class GpuNativeGuard {
    private static final String API = "admissionregistration.k8s.io/v1";
    private static final String POLICY = "ValidatingAdmissionPolicy";
    private static final String BINDING = "ValidatingAdmissionPolicyBinding";
    private GpuNativeGuard() {}

    public static void apply(KubernetesClient client,String ns,String uid,GpuQuotaRules rules,Map<String,Long> approved) {
        GpuNativeQuota.checkNamespace(client,ns,uid);
        for (var obj : manifests(ns,uid,rules,approved)) {
            var api = client.genericKubernetesResources(API,obj.getKind());
            var current = api.withName(obj.getMetadata().getName()).get();
            if (current == null) { api.resource(obj).create(); continue; }
            GpuNativeQuota.checkOwner(current,ns,uid);
            if (!Objects.equals(current.get("spec"),obj.get("spec"))) {
                current.setAdditionalProperty("spec",obj.getAdditionalProperties().get("spec"));
                api.resource(current).lockResourceVersion(current.getMetadata().getResourceVersion()).update();
            }
        }
    }

    public static boolean effective(KubernetesClient client,String ns,String uid,GpuQuotaRules rules,Map<String,Long> approved) {
        GpuNativeQuota.checkNamespace(client,ns,uid);
        var expected = manifests(ns,uid,rules,approved);
        for (var obj : expected) {
            var live = client.genericKubernetesResources(API,obj.getKind()).withName(obj.getMetadata().getName()).get();
            if (live == null || live.getMetadata().getDeletionTimestamp() != null) return false;
            GpuNativeQuota.checkOwner(live,ns,uid);
            if (!Objects.equals(live.get("spec"),obj.get("spec"))) return false;
            if (POLICY.equals(obj.getKind())) {
                Number observed = live.get("status","observedGeneration");
                List<?> warnings = live.get("status","typeChecking","expressionWarnings");
                if (observed == null || live.getMetadata().getGeneration() == null
                        || observed.longValue() != live.getMetadata().getGeneration() || warnings != null && !warnings.isEmpty()) return false;
            }
        }
        // Match the policy revision's own message; RBAC, quota or unrelated webhook denial proves nothing.
        var podPolicy = expected.getFirst();
        String marker = podPolicy.get("spec","validations",0,"message");
        var probe = new PodBuilder().withNewMetadata().withGenerateName("gpu-guard-probe-").withNamespace(ns).endMetadata()
                .withNewSpec().withNewSecurityContext().withRunAsNonRoot(true).withNewSeccompProfile()
                .withType("RuntimeDefault").endSeccompProfile().endSecurityContext()
                .addNewContainer().withName("test").withImage("registry.k8s.io/pause:3.10")
                .withNewSecurityContext().withAllowPrivilegeEscalation(false).withNewCapabilities()
                .withDrop("ALL").endCapabilities().endSecurityContext()
                .withNewResources().addToRequests("cpu",new Quantity("1m")).addToLimits("cpu",new Quantity("1m"))
                .addToRequests("memory",new Quantity("4Mi")).addToLimits("memory",new Quantity("4Mi"))
                .addToLimits("gpu-probe.platform.invalid/unapproved",new Quantity("1"))
                .endResources().endContainer().endSpec().build();
        try {
            client.pods().inNamespace(ns).resource(probe).dryRun().create();
            return false;
        } catch (KubernetesClientException e) {
            return e.getCode() == 403 && e.getMessage() != null && e.getMessage().contains(marker)
                    && e.getMessage().contains(podPolicy.getMetadata().getName());
        }
    }

    static List<GenericKubernetesResource> manifests(String ns,String uid,GpuQuotaRules rules,Map<String,Long> approved) {
        var hard = rules.hardLimits(approved);
        Set<String> allowed = new TreeSet<>();
        hard.forEach((k,v) -> { if (v > 0) allowed.add(k.substring("requests.".length())); });
        String others = literals(rules.otherResourceKeys());
        String keys = literals(allowed);
        String label = quote(GpuQuotaRules.SPEC_LABEL);
        String validKey = "!k.contains('/') || k in " + others + " || k in " + keys;
        String keyCheck = "variables.containers.all(c, !has(c.resources) || ((!has(c.resources.requests) || c.resources.requests.all(k," + validKey
                + ")) && (!has(c.resources.limits) || c.resources.limits.all(k," + validKey
                + ")))) && (!has(object.spec.overhead) || object.spec.overhead.all(k," + validKey + "))";
        String selectedKeys = keys + ".filter(k, variables.containers.exists(c, has(c.resources) && "
                + "((has(c.resources.requests) && k in c.resources.requests) || (has(c.resources.limits) && k in c.resources.limits)))"
                + " || (has(object.spec.overhead) && k in object.spec.overhead))";
        var vars = List.of(variable("containers","object.spec.containers + (has(object.spec.initContainers) ? object.spec.initContainers : [])"),
                variable("gpuKeys",selectedKeys),variable("sku","has(object.metadata.labels) && " + label
                        + " in object.metadata.labels ? object.metadata.labels[" + label + "] : ''"));
        var allowedPairs = new ArrayList<String>();
        new TreeMap<>(approved).forEach((id,limit) -> {
            if (limit == 0) return;
            String key = rules.resourceKeys().get(id);
            String specMatch = GpuQuotaRules.GENERIC.equals(key) ? "variables.sku == " + quote(id)
                    : "(variables.sku == '' || variables.sku == " + quote(id) + ")";
            if (!GpuQuotaRules.GENERIC.equals(key)) specMatch += " && " + nativePlacement(rules.selectors(id));
            allowedPairs.add("(variables.gpuKeys[0] == " + quote(key) + " && " + specMatch + ")");
        });
        String gpuSpec = allowedPairs.isEmpty() ? "false" : String.join(" || ",allowedPairs);
        String placement = "(!has(object.spec.nodeName) || object.spec.nodeName == '' || "
                + "(request.operation == 'UPDATE' && has(oldObject.spec.nodeName) && oldObject.spec.nodeName == object.spec.nodeName))"
                + " && (!has(object.spec.schedulerName) || object.spec.schedulerName in ['', 'default-scheduler'])";
        String classify = "variables.gpuKeys.size() == 0 || (variables.gpuKeys.size() == 1 && (" + gpuSpec + ") && " + placement + ")";
        String revision = digest(keyCheck + selectedKeys + classify);
        String marker = "GPU quota " + revision + " rejects an unapproved extended resource";
        var podSpec = policySpec(ns, List.of("pods","pods/resize","pods/ephemeralcontainers"),List.of("CREATE","UPDATE"),
                List.of(validation(keyCheck,marker),validation(classify,"GPU specification, resource key or scheduling constraints conflict")));
        String knownNonGpu = "!k.contains('/') || k in " + others;
        String resources = "(!has(r.claims) || r.claims.size() == 0) && "
                + "(!has(r.requests) || r.requests.all(k," + knownNonGpu + ")) && "
                + "(!has(r.limits) || r.limits.all(k," + knownNonGpu + "))";
        String supported = "(!has(variables.ps.resourceClaims) || variables.ps.resourceClaims.size() == 0) && "
                + "variables.containers.all(c,!has(c.resources) || !has(dyn(c.resources).claims) || dyn(c.resources).claims.size() == 0) && "
                + "(!has(variables.ps.resources) || [variables.ps.resources].all(r," + resources + ")) && "
                + "(!has(variables.ps.ephemeralContainers) || variables.ps.ephemeralContainers.all(c,!has(c.resources) || [c.resources].all(r,"
                + resources + ")))";
        var podVars = new ArrayList<>(vars);
        podVars.add(variable("ps","dyn(object.spec)"));
        podSpec.put("variables",podVars);
        podSpec.put("validations",List.of(validation(keyCheck,marker),validation(classify,"GPU specification, resource key or scheduling constraints conflict"),
                validation(supported,"Unsupported device request in resourceClaims, Pod resources or ephemeral containers")));
        // A simulated webhook challenge must reach the independently authenticated remote admission endpoint.
        // Permit finalizer updates on draining Pods even after the grant or node has gone away.
        var allocationChanged = Map.of("name","allocation-changed","expression",
                "request.operation != 'UPDATE' || oldObject.spec != object.spec || "
                + "has(oldObject.metadata.labels) != has(object.metadata.labels) || "
                + "(has(object.metadata.labels) && oldObject.metadata.labels != object.metadata.labels)");
        podSpec.put("matchConditions",List.of(allocationChanged, Map.of("name","exclude-webhook-challenge","expression",
                "!(has(request.dryRun) && request.dryRun == true && request.operation == 'CREATE' && has(object.metadata.name)"
                + " && object.metadata.name.matches('^gpu-quota-probe-[a-f0-9]{8}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{4}-[a-f0-9]{12}$'))")));
        var bindingSpec = policySpec(ns, List.of("bindings","pods/binding"),List.of("CREATE"),
                List.of(validation("request.userInfo.username == 'system:kube-scheduler'","GPU-managed namespaces require trusted scheduler bindings")));
        var quotaSpec = policySpec(ns,List.of("resourcequotas","resourcequotas/status"),List.of("CREATE","UPDATE","DELETE"),
                List.of(validation("request.name != " + quote(GpuNativeQuota.NAME)
                        + " || (has(namespaceObject.metadata.deletionTimestamp) && request.operation == 'DELETE')"
                        + " || (request.subResource == 'status' && request.userInfo.username in "
                        + "['system:kube-controller-manager','system:serviceaccount:kube-system:resourcequota-controller'])"
                        + " || authorizer.group('admissionregistration.k8s.io').resource('validatingadmissionpolicies').check('update').allowed()",
                        "The platform GPU quota is managed by the cluster quota administrator")));
        var result = new ArrayList<GenericKubernetesResource>();
        var specs = List.of(podSpec,bindingSpec,quotaSpec);
        var types = List.of("pods","bind","quota");
        for (int i=0; i<specs.size(); i++) {
            String name = "gpu-" + types.get(i) + "-" + uid;
            result.add(object(POLICY,name,ns,uid,specs.get(i)));
            result.add(object(BINDING,name,ns,uid,Map.of("policyName",name,"validationActions",List.of("Deny"))));
        }
        return result;
    }

    private static Map<String,Object> policySpec(String ns,List<String> resources,List<String> operations,List<Map<String,String>> validations) {
        var rule = Map.of("apiGroups",List.of(""),"apiVersions",List.of("v1"),"resources",resources,
                "scope","Namespaced","operations",operations);
        var match = Map.of("namespaceSelector",Map.of("matchLabels",Map.of("kubernetes.io/metadata.name",ns)),
                "objectSelector",Map.of(),"matchPolicy","Equivalent","resourceRules",List.of(rule));
        var spec = new LinkedHashMap<String,Object>();
        spec.put("matchConstraints",match);
        spec.put("failurePolicy","Fail");
        spec.put("validations",validations);
        return spec;
    }

    private static GenericKubernetesResource object(String kind,String name,String ns,String uid,Map<String,Object> spec) {
        var obj = new GenericKubernetesResource();
        obj.setApiVersion(API);
        obj.setKind(kind);
        obj.setMetadata(new ObjectMetaBuilder().withName(name).addToAnnotations(GpuNativeQuota.OWNER,uid)
                .addToOwnerReferences(GpuNativeQuota.owner(ns,uid)).build());
        obj.setAdditionalProperty("spec",spec);
        return obj;
    }

    // Native resource names already identify the device. Explicit product, pool or memory conditions
    // must still be compatible with at least one known supply for this key.
    private static String nativePlacement(List<Map<String,String>> selectors) {
        var choices = new TreeSet<String>();
        for (var selector : selectors) {
            choices.add(new TreeMap<>(selector).entrySet().stream().map(e -> quote(e.getKey()) + ":" + quote(e.getValue()))
                    .collect(Collectors.joining(",","{","}")));
        }
        String nodeSelector = "(!has(object.spec.nodeSelector) || s.all(k,!(k in object.spec.nodeSelector) || s[k] == object.spec.nodeSelector[k]))";
        String matches = "!(e.key in s) || e.operator == 'Exists' || "
                + "(e.operator == 'In' && s[e.key] in e.values) || (e.operator == 'NotIn' && !(s[e.key] in e.values)) || "
                + "(e.operator in ['Gt','Lt'] && s[e.key].matches('^-?[0-9]+$') && e.values.size() == 1 && "
                + "(e.operator == 'Gt' ? int(s[e.key]) > int(e.values[0]) : int(s[e.key]) < int(e.values[0])))";
        String required = "object.spec.affinity.nodeAffinity.requiredDuringSchedulingIgnoredDuringExecution";
        String affinity = "(!has(object.spec.affinity) || !has(object.spec.affinity.nodeAffinity) || !has(" + required + ") || "
                + required + ".nodeSelectorTerms.exists(t,!has(t.matchExpressions) || t.matchExpressions.all(e," + matches + ")))";
        return "[" + String.join(",",choices) + "].exists(s," + nodeSelector + " && " + affinity + ")";
    }

    private static Map<String,String> validation(String expression,String message) {
        return Map.of("expression",expression,"message",message,"reason","Forbidden");
    }
    private static Map<String,String> variable(String name,String expression) {
        return Map.of("name",name,"expression",expression);
    }
    private static String literals(Collection<String> keys) {
        return keys.stream().sorted().map(GpuNativeGuard::quote).collect(Collectors.joining(",","[","]"));
    }
    private static String quote(String s) {
        if (!s.matches("[a-zA-Z0-9_.\\-/]*")) throw new IllegalArgumentException("资源标识含不支持的字符：" + s);
        return "'" + s + "'";
    }
    private static String digest(String s) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8)),0,10);
        } catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }
}
