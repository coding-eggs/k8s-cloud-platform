import type { K8sCondition, K8sListenerSet } from '../types'

type Badge = { text: string; type: 'success' | 'warning' | 'danger' | 'info'; tip: string; conflicted?: boolean }
type Conditions = K8sListenerSet['conditions']

function reason(c: K8sCondition): string {
  return [c.reason || `${c.type}=${c.status || 'Unknown'}`, c.message].filter(Boolean).join(' ')
}

/** 单条监听的 Programmed=True 不能覆盖端口冲突、引用失败或未接受状态。 */
function conditionIssue(conditions: Conditions, https: boolean, parent = false): Badge | undefined {
  const get = (type: string) => conditions?.find(c => c.type === type)
  const conflict = get('Conflicted')
  const refs = get('ResolvedRefs')
  const accepted = get('Accepted')
  const programmed = get('Programmed')
  if (conflict?.status === 'True') return { text: '端口冲突', type: 'danger', tip: reason(conflict), conflicted: true }
  if (refs?.status === 'False') {
    return { text: https ? '证书引用失败' : '引用失败', type: 'danger', tip: reason(refs) }
  }
  if (accepted?.status === 'False') return { text: '未接受', type: 'danger', tip: reason(accepted) }
  // Istio 会把父 Gateway 地址告警写入 ListenerSet 顶层，正常监听仍可转发流量。
  if (programmed?.status === 'False' && !(parent && programmed.reason === 'AddressNotUsable')) {
    return { text: '未生效', type: 'danger', tip: reason(programmed) }
  }
  if (https && refs?.status !== 'True') {
    return { text: '证书待确认', type: 'info', tip: refs ? reason(refs) : '等待网关确认 HTTPS 证书引用（ResolvedRefs）' }
  }
  const unknown = [conflict, refs, accepted, programmed].find(c => c && c.status !== 'True' && c.status !== 'False')
  if (unknown) return { text: '待确认', type: 'info', tip: reason(unknown) }
  if (!parent && !programmed) return { text: '状态未知', type: 'info', tip: '等待网关上报监听器状态（Programmed）' }
}

const active: Badge = { text: '已生效', type: 'success', tip: '' }

/** 列表汇总和详情逐条使用同一份判定。顶层 Accepted=False 时旧的监听器状态不能代表当前可用。 */
export function listenerSetStatus(row: K8sListenerSet) {
  const parentIssue = conditionIssue(row.conditions, false, true)
  const byName = new Map(row.listenerStatuses?.map(st => [st.name, st]))
  const listeners = (row.listeners ?? []).map(l => {
    const status = byName.get(l.name)
    const badge = parentIssue ?? conditionIssue(status?.conditions, l.protocol === 'HTTPS') ?? active
    return { ...l, attachedRoutes: status?.attachedRoutes ?? null, badge }
  })
  const summary = (): Badge => {
    if (parentIssue) return parentIssue
    if (!listeners.length) return { text: '未知', type: 'info', tip: '暂无监听器' }
    const issues = listeners.filter(l => l.badge.type !== 'success')
    if (!issues.length) {
      const top = row.conditions?.find(c => c.type === 'Programmed' && c.status === 'False' && c.reason === 'AddressNotUsable')
      return top ? { ...active, tip: '父 Gateway 地址告警，不影响已生效的监听器。' + reason(top) } : active
    }
    const conflict = issues.find(l => l.badge.conflicted)
    const failed = conflict ?? issues.find(l => l.badge.type === 'danger')
    const first = failed ?? issues[0]!
    const ok = listeners.length - issues.length
    const tip = `${ok}/${listeners.length} 个监听器已生效。\n` + issues.map(l =>
      `${l.name || l.port} · ${l.badge.text} · ${l.badge.tip}`).join('\n')
    if (ok && !conflict) return { text: '部分生效', type: 'warning', tip }
    return { ...first.badge, tip }
  }
  return { summary: summary(), listeners }
}
