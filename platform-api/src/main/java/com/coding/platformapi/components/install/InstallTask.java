package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.platformapi.components.ReleaseSpec;

import java.util.List;

/**
 * 异步组件操作。表单可能含有证书和密码，对象摘要只显示操作标识。
 *
 * @param id 已持久化的操作记录标识
 * @param clusterId 目标集群标识
 * @param componentCode 本次操作的组件编码
 * @param action 操作记录中的安装、升级或卸载等动作
 * @param releases 按配方顺序交给执行面的发布配置
 */
public record InstallTask(Long id, String clusterId, String componentCode, ComponentAction action,
                          List<ReleaseSpec> releases) {
    @Override
    public String toString() {
        return "InstallTask[id=" + id + "]";
    }
}
