package com.coding.common.models.k8s;

import lombok.AllArgsConstructor;
import lombok.Getter;

/** 区分 Kubernetes Service 的访问类型。 */
@Getter
@AllArgsConstructor
public enum ServiceType {

    ClusterIP("ClusterIP"),
    NodePort("NodePort"),
    LoadBalancer("LoadBalancer"),
    ExternalName("ExternalName"),

    ;

    private final String type;

}
