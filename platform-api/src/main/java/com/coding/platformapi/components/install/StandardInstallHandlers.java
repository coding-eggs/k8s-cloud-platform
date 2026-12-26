package com.coding.platformapi.components.install;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 不需要额外表单或集群联动的组件，共用标准 Chart 行为并按配方编码注册。 */
@Configuration(proxyBeanMethods = false)
class StandardInstallHandlers {

    @Bean("metrics-server")
    ComponentInstallHandler metricsServer() {
        return ComponentInstallHandler.STANDARD;
    }

    @Bean("cert-manager")
    ComponentInstallHandler certManager() {
        return ComponentInstallHandler.STANDARD;
    }
}
