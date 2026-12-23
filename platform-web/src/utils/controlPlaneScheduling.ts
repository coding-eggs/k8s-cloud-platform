import type { Toleration } from '../types/workload'

/** 提示租户不能使用的控制面容忍，管理员代管仍可配置。 */
export function mayTolerateControlPlane(t: Toleration): boolean {
  const key = t.key?.trim()
  return key === 'node-role.kubernetes.io/control-plane' || key === 'node-role.kubernetes.io/master'
    || (!key && t.operator === 'Exists')
}
