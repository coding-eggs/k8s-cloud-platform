package com.coding.k8sserver.components.install;

import com.coding.common.exception.CloudPlatformException;
import com.coding.common.exception.EnumResponseType;
import tools.jackson.databind.JsonNode;

import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 只允许内置 Chart 会管理的资源类型。路径的组、版本和复数名均由执行面确定。
 *
 * @param kind 资源类型
 * @param namespace 实际作用域，集群级资源为空串
 * @param name 资源名
 */
record UninstallObject(String kind, String namespace, String name) {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9.:-]*");
    private static final Set<String> CLUSTER = Set.of("CustomResourceDefinition", "ClusterRole",
            "ClusterRoleBinding", "MutatingWebhookConfiguration", "ValidatingWebhookConfiguration",
            "StorageClass", "VolumeSnapshotClass", "CSIDriver", "TektonConfig");

    /** 省略命名空间时只对命名空间级对象补 Helm 发布所在的命名空间。 */
    static UninstallObject from(JsonNode document, String defaultNamespace) {
        String kind = document.path("kind").asString("");
        String name = document.at("/metadata/name").asString("");
        JsonNode field = document.at("/metadata/namespace");
        String namespace = field.isMissingNode() && !CLUSTER.contains(kind) ? defaultNamespace : field.asString("");
        if (!NAME.matcher(name).matches() || !field.isMissingNode() && !field.isString()
                || CLUSTER.contains(kind) != namespace.isEmpty()
                || !namespace.isEmpty() && !NAME.matcher(namespace).matches()) {
            throw invalid();
        }
        UninstallObject object = new UninstallObject(kind, namespace, name);
        if (!object.version().equals(document.path("apiVersion").asString(""))) {
            throw invalid();
        }
        return object;
    }

    /** 内置发布无权删除任意资源，尤其不允许 Namespace、PVC、PV 或嵌套 List。 */
    String version() {
        return switch (kind) {
            case "ServiceAccount", "Service", "ConfigMap", "Secret" -> "v1";
            case "Deployment", "DaemonSet" -> "apps/v1";
            case "Role", "RoleBinding", "ClusterRole", "ClusterRoleBinding" -> "rbac.authorization.k8s.io/v1";
            case "MutatingWebhookConfiguration", "ValidatingWebhookConfiguration" -> "admissionregistration.k8s.io/v1";
            case "CustomResourceDefinition" -> "apiextensions.k8s.io/v1";
            case "CSIDriver", "StorageClass" -> "storage.k8s.io/v1";
            case "VolumeSnapshotClass" -> "snapshot.storage.k8s.io/v1";
            case "Certificate", "Issuer" -> "cert-manager.io/v1";
            case "TektonConfig" -> "operator.tekton.dev/v1alpha1";
            case "Instrumentation" -> "opentelemetry.io/v1alpha1";
            case "OpenTelemetryCollector" -> "opentelemetry.io/v1beta1";
            case "AlertmanagerConfig" -> "monitoring.coreos.com/v1alpha1";
            case "Prometheus", "Alertmanager", "ServiceMonitor", "PrometheusRule" -> "monitoring.coreos.com/v1";
            default -> throw invalid();
        };
    }

    String plural() {
        return kind.toLowerCase(Locale.ROOT) + (kind.endsWith("Class") || "Prometheus".equals(kind) ? "es" : "s");
    }

    String path() {
        String scope = namespace.isEmpty() ? "" : "namespaces/" + namespace + "/";
        return UninstallResources.path(version(), scope + plural()) + "/" + name;
    }

    private static CloudPlatformException invalid() {
        return new CloudPlatformException(EnumResponseType.ERROR, "发布含未核实的资源类型或作用域，不能卸载");
    }
}
