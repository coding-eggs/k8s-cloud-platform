import type { Toleration } from '../types/workload'

/** 接入集群时显式发送默认值。编辑时仅提交改动，避免旧表单把已收紧的权限重新打开。 */
export function controlPlaneSchedulingChange(
  initial: boolean | undefined, current: boolean,
): { allowTenantControlPlaneScheduling?: boolean } {
  return initial === current ? {} : { allowTenantControlPlaneScheduling: current }
}

/** 仅提示常见控制面容忍。实际准入由服务端根据集群设置判定。 */
export function mayTolerateControlPlane(t: Toleration): boolean {
  const key = t.key?.trim()
  return key === 'node-role.kubernetes.io/control-plane' || key === 'node-role.kubernetes.io/master'
    || (!key && t.operator === 'Exists')
}
