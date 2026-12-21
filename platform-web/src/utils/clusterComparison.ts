import { clusterVersion, versionLabels, type VersionField } from './clusterVersions.ts'
import { healthSummary } from './componentHealth.ts'
import type { K8sCluster, K8sComponentStatus } from '@/types'

export interface ComparisonRow {
  key: string
  label: string
  source: string
  tips?: string[]
  values: (string | null)[]
  different: boolean
  incomplete: boolean
  comparable: boolean
}

const notApplicable = '不适用'
const componentStates = {
  INSTALLED_HEALTHY: '已安装 · 健康',
  INSTALLED_UNHEALTHY: '已安装 · 异常',
  NOT_INSTALLED: '未安装',
  UNKNOWN: null,
}

// 只投影规格类的表单项。任意 JSON / 自由文本可能包含凭据或长片段。
const settingTypes = new Set(['number', 'boolean', 'resources', 'size', 'storageClass', 'select',
  'duration', 'intString', 'windowMiB', 'portRange', 'ports'])

function settingValue(value: unknown): string | null {
  if (value === null || value === undefined) return null
  if (typeof value !== 'object') return String(value)
  return JSON.stringify(value, (_, item: unknown) => {
    if (!item || typeof item !== 'object' || Array.isArray(item)) return item
    return Object.fromEntries(Object.entries(item).sort(([a], [b]) => a.localeCompare(b)))
  })
}

export function compareClusters(clusters: K8sCluster[], components: Record<string, K8sComponentStatus[]>): ComparisonRow[] {
  const rows: ComparisonRow[] = []
  function add(key: string, label: string, source: string, values: (string | null | undefined)[], tips?: string[]) {
    const cells = values.map(value => value?.trim() || null)
    const known = cells.filter(value => value !== null && value !== notApplicable)
    rows.push({ key, label, source, tips, values: cells, different: new Set(known).size > 1,
      incomplete: cells.includes(null), comparable: known.length >= 2 })
  }
  for (const field of Object.keys(versionLabels) as VersionField[]) {
    const facts = clusters.map(c => clusterVersion(c, field, components[c.clusterId]))
    const sources = new Set(facts.map(f => f.source))
    add(field, versionLabels[field], sources.size === 1 ? facts[0]!.source : '探测优先，缺失时用登记值',
      facts.map(f => f.value), facts.map(f => f.tip))
  }
  for (const [field, label] of [
    ['ipStack', 'IP 栈'], ['clusterRole', '集群角色'],
  ] as const) {
    add(field, label, '集群登记', clusters.map(cluster => cluster[field]))
  }

  const catalog = new Map<string, string>()
  const snapshots = clusters.map(cluster => {
    const statuses = components[cluster.clusterId] ?? []
    for (const status of statuses) catalog.set(status.code, status.name)
    return new Map(statuses.map(status => [status.code, status]))
  })
  for (const [code, name] of catalog) {
    const statuses = snapshots.map(snapshot => snapshot.get(code))
    add(code + ':state', name + ' · 状态', '组件探测', statuses.map(s =>
      s?.state === 'INSTALLED_UNHEALTHY' ? healthSummary(s) : s && componentStates[s.state]))
    if (!statuses.some(s => s?.state.startsWith('INSTALLED_'))) continue
    for (const [field, label, source] of [
      ['version', '应用版本', '组件探测'], ['namespace', '命名空间', '组件探测'],
      ['installedChartVersion', 'Chart 版本', '安装记录'],
    ] as const) {
      if (field === 'version' && (code === 'calico' || code === 'istio')) continue
      add(code + ':' + field, name + ' · ' + label, source, statuses.map(s => {
        if (!s || s.state === 'UNKNOWN') return null
        return s.state === 'NOT_INSTALLED' ? notApplicable : s[field]
      }))
    }
    const settings = new Map<string, string>()
    for (const status of statuses) {
      // 没有成功记录时服务端也会填最近一次失败尝试的表单值。只用成功安装留存的快照。
      if (!status?.installedChartVersion || !status.state.startsWith('INSTALLED_')) continue
      for (const field of status.editableFields ?? []) {
        if (settingTypes.has(field.type) && field.currentValue != null) settings.set(field.key, field.label)
      }
    }
    for (const [key, label] of settings) {
      add(code + ':setting:' + key, name + ' · ' + label, '安装快照', statuses.map(s => {
        if (s?.state === 'NOT_INSTALLED') return notApplicable
        if (!s?.installedChartVersion || s.state === 'UNKNOWN') return null
        const field = s.editableFields?.find(f => f.key === key && settingTypes.has(f.type))
        return settingValue(field?.currentValue)
      }))
    }
  }
  return rows
}
