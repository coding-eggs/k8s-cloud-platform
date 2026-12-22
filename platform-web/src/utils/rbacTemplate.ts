import type { PolicyRule } from '@/types'

export function cloneRules(rules: PolicyRule[]): PolicyRule[] {
  return rules.map(rule => ({
    ...rule,
    apiGroups: [...(rule.apiGroups ?? [])],
    resources: [...(rule.resources ?? [])],
    verbs: [...(rule.verbs ?? [])],
    resourceNames: rule.resourceNames?.slice(),
  }))
}

export function syncMessage(failed?: string[]): string {
  return failed?.length
    ? `模板已保存，但未能同步到 ${failed.join('、')}。请检查集群连接和权限后重下发模板。`
    : ''
}
