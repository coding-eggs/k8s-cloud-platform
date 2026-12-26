package com.coding.k8sserver.components.install;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 只需要标准 Helm 或清单执行的组件也按编码登记，保留逐条授权和通用就绪检查。 */
@Configuration(proxyBeanMethods = false)
class StandardLifecycles {

    @Bean("metrics-server")
    ComponentLifecycle metricsServer() {
        return ComponentLifecycle.STANDARD;
    }

    @Bean("cert-manager")
    ComponentLifecycle certManager() {
        return ComponentLifecycle.STANDARD;
    }

    @Bean("csi-driver-nfs")
    ComponentLifecycle csiDriverNfs() {
        return ComponentLifecycle.STANDARD;
    }
}
