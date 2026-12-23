import type { ComponentHealthIssue, ComponentWorkload, K8sComponentStatus } from '../types.ts'

export type ComponentDimension = 'coreServices' | 'nodeCoverage'

/** 与 ClusterComponentService.canServe 同步。安装依赖仍需另查具体功能的阻断原因。 */
export function canServe(row: K8sComponentStatus): boolean {
  return row.state === 'INSTALLED_HEALTHY' ||
    (row.state === 'INSTALLED_UNHEALTHY' && (row.ready ?? 0) > 0 && (row.desired ?? 0) > 0)
}

type Level = 'ready' | 'warning' | 'unknown' | 'none'

const labels = {
  OFFLINE: '节点离线', NODE: '节点未就绪', WORKLOAD: '组件异常', SCHEDULING: '调度失败',
  CONFIG: '部署配置', PENDING: '等待就绪', UNKNOWN: '原因待确认', STALE: '待重新探测',
}

function describeWorkload(item: ComponentWorkload, nodes: boolean) {
  const { ready, desired } = item
  const issues = item.issues ?? []
  const counts = ready != null && desired != null ? `${ready}/${desired} ${nodes ? '节点' : '副本'}` : ''
  let level: Level
  if (issues.some(i => i.category === 'WORKLOAD')) level = 'warning'
  else if (ready == null || desired == null || issues.some(i => i.category === 'STALE')) level = 'unknown'
  else if (nodes && desired === 0 && ready === 0 && issues.every(i => i.category === 'CONFIG')) level = 'none'
  else if (ready !== desired || !desired || issues.length) level = 'warning'
  else level = 'ready'
  return { ...item, level, counts, issues }
}

/** 同样的比例只写一次。各个 DaemonSet 可能覆盖不同节点，不能累加，也不按全就绪的项数推算。 */
function nodeCounts(items: ReturnType<typeof describeWorkload>[]): string {
  const ratios = new Map<string, number>()
  let unknown = 0
  let missing = 0
  for (const item of items) {
    if (item.level === 'unknown') unknown++
    else if (!item.counts) missing++
    else ratios.set(item.counts, (ratios.get(item.counts) ?? 0) + 1)
  }
  const parts = [...ratios].map(([ratio, count]) => count > 1 ? `${count} 项各 ${ratio}` : ratio)
  if (missing) parts.push(`${missing} 项未就绪`)
  if (unknown) parts.push(`${unknown} 项未知`)
  return parts.join('、')
}

/** 旧版响应只带主工作负载。DaemonSet 的就绪数描述节点，不能据此推断核心服务。 */
function workloads(row: K8sComponentStatus, dimension: ComponentDimension): ComponentWorkload[] | null {
  const reported = row[dimension]
  if (row.coreServices != null || row.nodeCoverage != null) return reported ?? null
  const daemon = row.workloadKind?.toLowerCase() === 'daemonset'
  if (daemon !== (dimension === 'nodeCoverage')) return null
  return [{
    name: row.workloadName || row.name, kind: row.workloadKind || '', namespace: row.namespace || '',
    ready: row.ready, desired: row.desired, issues: row.healthIssues,
  }]
}

/** 一行内可能有多个 DaemonSet，分母各自独立，不能将服务覆盖的节点数相加。 */
export function componentDimension(row: K8sComponentStatus, dimension: ComponentDimension) {
  const nodes = dimension === 'nodeCoverage'
  const installed = row.state.startsWith('INSTALLED_')
  const reported = installed ? workloads(row, dimension) : null
  const items = (reported ?? []).map(item => describeWorkload(item, nodes))
  const active = items.filter(i => i.level !== 'none')
  const readyCount = active.filter(i => i.level === 'ready').length
  const counts = active.length <= 1
    ? active[0]?.counts ?? ''
    : nodes ? nodeCounts(active) : `${readyCount}/${active.length} 项`
  const issues = (active.length ? active : items).flatMap(item => item.issues)
  let level: Level
  let label: string
  if (row.state === 'NOT_INSTALLED') {
    level = 'none'
    label = '—'
  } else if (!reported) {
    level = 'unknown'
    label = '未探测'
  } else if (!active.length) {
    level = 'none'
    label = items.length ? '无目标节点' : nodes ? '无需逐节点部署' : '无独立服务'
  } else if (active.some(i => i.level === 'warning')) {
    level = 'warning'
    const partial = active.some(i => (i.ready ?? 0) > 0)
    const updating = active.every(i => i.ready === i.desired && (i.desired ?? 0) > 0)
    label = updating ? '待就绪' : nodes ? (partial ? '部分覆盖' : '未覆盖') : (partial ? '部分就绪' : '未就绪')
  } else if (readyCount !== active.length) {
    level = 'unknown'
    label = issues.some(i => i.category === 'STALE') ? '待重新探测' : '状态未知'
  } else {
    level = 'ready'
    label = nodes ? '全部覆盖' : '已就绪'
  }
  return { level, label, counts, items, issues }
}

/** 概览与组件列表共用同一份探测摘要，操作结果单独显示。 */
export function componentSummary(rows: K8sComponentStatus[]): string {
  const installed = rows.filter(s => s.state.startsWith('INSTALLED_'))
  const missing = rows.filter(s => s.state === 'NOT_INSTALLED')
  const unknown = rows.length - installed.length - missing.length
  const core = installed.filter(s => componentDimension(s, 'coreServices').level === 'warning').length
  const nodes = installed.filter(s => componentDimension(s, 'nodeCoverage').level === 'warning').length
  const features = new Set(missing.flatMap(s => s.features))
  const parts = [`共 ${rows.length} 个组件，已安装 ${installed.length} 个`]
  if (core) parts.push(`${core} 个组件的核心服务未完全就绪`)
  if (nodes) parts.push(`${nodes} 个组件的节点覆盖需检查`)
  if (missing.length) parts.push(`${missing.length} 个未安装（影响 ${features.size} 项功能）`)
  if (unknown) parts.push(`${unknown} 个未探测`)
  return parts.join('，')
}

/** 只改变管理页文案，沿用后端的安装状态与功能门控。 */
export function replicaStatus(row: K8sComponentStatus): string {
  if (row.healthIssues?.some(i => i.category === 'STALE')) return '待重新探测'
  if (row.desired === 0) return '无就绪副本'
  if (row.desired != null && row.ready != null && row.ready >= row.desired) return '等待可用'
  if (row.ready != null && row.ready > 0 && row.desired != null && row.ready < row.desired) return '部分可用'
  return '未就绪'
}

export function healthSummary(row: K8sComponentStatus): string {
  function reasons(issues: ComponentHealthIssue[]) {
    return new Set(issues.filter(i => i.category !== 'STALE').map(i => labels[i.category]).filter(Boolean))
  }
  if (row.coreServices == null && row.nodeCoverage == null) {
    if (row.state === 'INSTALLED_HEALTHY') return '已安装 · 健康'
    return [replicaStatus(row), ...reasons(row.healthIssues ?? [])].join(' · ')
  }
  const core = componentDimension(row, 'coreServices')
  const coverage = componentDimension(row, 'nodeCoverage')
  const parts = [core.level === 'none' ? core.label : `核心服务${core.label}`, ...reasons(core.issues)]
  if (coverage.items.length || coverage.level !== 'none') {
    parts.push(coverage.level === 'none' ? coverage.label : `节点${coverage.label}`, ...reasons(coverage.issues))
  }
  return parts.join(' · ')
}
