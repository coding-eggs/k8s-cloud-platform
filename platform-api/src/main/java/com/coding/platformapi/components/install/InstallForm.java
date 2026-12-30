package com.coding.platformapi.components.install;

import com.coding.common.models.k8s.dto.ComponentAction;
import com.coding.common.models.k8s.dto.GpuOperatorPreflightDTO;
import com.coding.platformapi.components.ComponentRecipe;
import com.coding.platformapi.models.ComponentApplyRequest;

import java.util.Map;

/**
 * 请求线程的安装输入。表单可能含有私钥和口令，异步执行只接收组件解析后的配置。
 *
 * @param request 本次提交的组件表单
 * @param operator 发起人
 * @param recipe 与目标集群画像匹配的配方
 * @param action 未指定操作时已补为安装
 * @param history 已生效记录与本次回填基线
 * @param variables 由表单、历史和配方默认值确定的公共模板变量
 * @param preflight GPU 安装或升级时在依赖检查前取得的探测结果，其他组件为空
 */
public record InstallForm(ComponentApplyRequest request, String operator, ComponentRecipe recipe,
                          ComponentAction action, InstallHistory history, Map<String, String> variables,
                          GpuOperatorPreflightDTO preflight) {

    @Override
    public String toString() {
        return "InstallForm[componentCode=" + request.getComponentCode() + "]";
    }
}
