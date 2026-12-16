package com.coding.common.models.k8s.dto;

import java.util.List;
import java.util.Map;

public record NativeAdmissionDTO(boolean supported, List<Entry> policies, List<Entry> bindings) {
    public enum Kind { ValidatingAdmissionPolicy, ValidatingAdmissionPolicyBinding }
    public enum Action { CREATE, UPDATE, DELETE }

    public record Entry(Kind kind, String name, String uid, String resourceVersion, String managedBy,
                        Map<String, Object> spec, List<String> warnings, boolean pending) {}

    public record Request(String clusterId, Kind kind, Action action, String name, String uid, String resourceVersion,
                          Map<String, Object> spec, String confirmation, String previewId) {}

    public record Preview(String yaml, List<String> bindings, boolean deny, String previewId) {}
}
