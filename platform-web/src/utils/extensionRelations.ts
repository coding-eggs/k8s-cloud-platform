import type { AdmissionWebhook, ClusterCrd, ExtensionSource, K8sComponentStatus } from '../types'

export type Extension = AdmissionWebhook | ClusterCrd
export type ExtensionFocus = { type: 'component'; code: string } | { type: 'resource'; item: Extension }

export function releaseKey(row?: ExtensionSource | null) {
  return row?.releaseName && row.releaseNamespace ? row.releaseNamespace + '/' + row.releaseName : undefined
}

export function controllerHint(row: Extension) {
  if (row.controller) return '控制器引用 ' + row.controller
  if (row.managedBy && /operator|controller/i.test(row.managedBy)) return '管理标签 ' + row.managedBy
  return ''
}

export function extensionComponents(row: Extension, components: K8sComponentStatus[]) {
  const direct = releaseKey(row)
  const service = releaseKey(row.serviceSource)
  const groups = 'group' in row ? [row.group] : [...new Set(row.rules.flatMap(r => r.apiGroups))]
  const exact = (component: K8sComponentStatus, key?: string) =>
    !!key && component.releases?.some(r => r.namespace + '/' + r.releaseName === key)
  const matches = components.map(component => {
    const known = component.extensionGroups ?? []
    const reasons: string[] = []
    const declared = exact(component, direct) === true
    if (declared) reasons.push('资源声明的 Helm 发布 ' + direct)
    if (row.controllerGroup && known.includes(row.controllerGroup)) reasons.push('控制器 API 组 ' + row.controllerGroup)
    if (exact(component, service)) reasons.push('回调 Service 的 Helm 发布 ' + service)
    const svcGroup = row.serviceSource?.controllerGroup
    if (svcGroup && known.includes(svcGroup)) reasons.push('回调 Service 的控制器 API 组 ' + svcGroup)
    const matched = groups.filter(g => g && g !== '*' && known.includes(g))
    if (matched.length) reasons.push(('group' in row ? '定义的 API 组 ' : '规则涉及 API 组 ') + matched.join('、'))
    return { component, reasons, declared }
  }).filter(m => m.reasons.length)
  const declarations = matches.filter(m => m.declared)
  return matches.map(m => ({
    ...m, owner: m.declared && declarations.length === 1,
  })).sort((a, b) => Number(b.owner) - Number(a.owner))
}

// 资源规则只说明可能触发；不根据匹配规则推断安装方。忽略没有具体指向的全局通配规则。
export function relatedReasons(hook: AdmissionWebhook, crd: ClusterCrd) {
  const reasons: string[] = []
  const suffix = '.' + crd.group
  const plural = crd.name.endsWith(suffix) ? crd.name.slice(0, -suffix.length) : ''
  if (plural && hook.rules.some(rule => {
    if (rule.scope && rule.scope !== '*' && rule.scope !== crd.scope) return false
    const group = rule.apiGroups.includes(crd.group)
    if (!group && !rule.apiGroups.includes('*')) return false
    if (hook.matchPolicy === 'Exact' && !rule.apiVersions.includes('*')
        && !crd.servedVersions.some(v => rule.apiVersions.includes(v))) return false
    return rule.resources.some(value => {
      const base = value.split('/')[0]
      return base === plural || (group && base === '*')
    })
  })) reasons.push('准入规则涉及该资源')
  if (crd.conversionTarget && crd.conversionStatus !== 'URL' && hook.status !== 'URL'
      && hook.target === crd.conversionTarget && hook.target.includes('/')) reasons.push('共用转换回调 Service 端口')
  if (releaseKey(crd) && releaseKey(crd) === releaseKey(hook)) reasons.push('同一 Helm 发布')
  return reasons
}

export function extensionIssue(item: Extension) {
  if ('type' in item) return item.paused || ['MISSING_SERVICE', 'MISSING_PORT', 'NO_ENDPOINT'].includes(item.status)
  return item.state !== 'ESTABLISHED' || ['MISSING_SERVICE', 'MISSING_PORT', 'NO_ENDPOINT'].includes(item.conversionStatus ?? '')
}
