import type { AppObjectRef, AppOverview } from '@/types'
import type { MetricPoint } from '@/types/metrics'

export interface Workload { key: string; name: string; canary: boolean; http: boolean; ingress: boolean }
export interface Definition { key: string; label: string; unit: string; kind: string; goodWhenNonZero: boolean }
export interface Dependency { key: string; status: string; instanceId?: string; metrics: Definition[] }
export interface MonitorView {
  start: number; end: number; step: number; workloads: Workload[]; objects: AppObjectRef[]
  releases: { releaseNo: number; ts: number }[]; dependencies: Dependency[]
  data: Record<string, Record<string, MetricPoint[]>>; issues: string[]
}

export function latest(view: MonitorView, subject: string, metric: string): number | undefined {
  const point = view.data[subject]?.[metric]?.at(-1)
  return point && view.end - point.ts <= view.step ? point.value : undefined
}

type SampleWindow = Pick<MonitorView, 'start' | 'end' | 'step'>
const zeroCounts: Record<string, string> = {
  unassigned: '全部分片已分配', urp: '所有分区均已充分复制', offline: '没有离线分区',
  ready: '没有就绪消息', unacked: '没有未确认消息', connections: '连接数持续为 0',
}

export function dependencyDisplay(m: Definition) {
  if (m.kind === 'STATE') return 'state'
  return Object.hasOwn(zeroCounts, m.key) ? 'bar' : 'line'
}

export function countSummary(key: string, points: MetricPoint[], win: SampleWindow) {
  if (!points.length || points.some(p => p.value !== 0)) return ''
  if (points.length !== 1 + (win.end - win.start) / win.step) return '已采样的值均为 0，部分样本缺失'
  return zeroCounts[key] ?? ''
}

type State = { tone: 'success' | 'warning' | 'danger' | 'unknown'; label: string; detail: string }

export function stateValue(m: Definition, value?: number): State {
  if (value == null) return { tone: 'unknown', label: '无数据', detail: '缺少采样' }
  if (m.key === 'health') {
    if (value === 1) return { tone: 'success', label: '健康', detail: '全部分片已分配' }
    if (value === -1) return { tone: 'warning', label: '告警', detail: '副本分片未分配' }
    if (value === -2) return { tone: 'danger', label: '异常', detail: '主分片未分配' }
    return { tone: 'warning', label: '非健康', detail: '未采到具体级别' }
  }
  const good = m.goodWhenNonZero ? value > 0 : value === 0
  if (m.key === 'alarms') return good
    ? { tone: 'success', label: '正常', detail: '无资源告警' }
    : { tone: 'danger', label: '告警', detail: value + ' 个资源告警' }
  return good ? { tone: 'success', label: '正常', detail: '存活检查通过' }
    : { tone: 'danger', label: '异常', detail: '存活检查未通过' }
}

/** Thanos range queries return samples aligned to start + n * step. */
export function stateHistory(m: Definition, points: MetricPoint[], win: SampleWindow) {
  const events: (State & { ts: number })[] = []
  if (!points.length) return { events, summary: '此时段没有采样数据' }
  const values = new Map(points.map(p => [p.ts, p.value]))
  let previous: number | undefined
  for (let ts = win.start; ts <= win.end; ts += win.step) {
    const value = values.get(ts)
    if (ts !== win.start && previous === value) continue
    const state = stateValue(m, value)
    if (ts !== win.start && previous != null && state.tone === 'success') state.label = '恢复' + state.label
    if (ts === win.start) state.detail = '窗口起始 · ' + state.detail
    events.push({ ts, ...state })
    previous = value
  }
  const first = events[0]!
  if (events.length === 1) {
    const summary = first.tone === 'success' ? '持续' + first.label + '，期间无状态变更'
      : '持续' + first.label + ' · ' + stateValue(m, previous).detail
    return { events: [], summary }
  }
  if (first.tone === 'success') events.shift()
  return { events: events.reverse(), summary: '' }
}

export const depCollection: Record<string, string> = {
  AMBIGUOUS_CLUSTER: '集群指标标签重名，无法归属此实例的数据',
  EXTERNAL: '外部连接，未配置探测', FORBIDDEN: '缺少实例监控权限或命名空间授权', UNAVAILABLE: '实例不可访问',
  DISABLED: '实例未启用指标采集', NO_PODS: '当前没有可采集的 Pod', FAILED: '读取采集目标失败',
  UNSUPPORTED: '当前实例类型没有业务指标',
  TIMEOUT: '依赖采集目标发现超时，请刷新重试',
}

export function health(view: MonitorView, overview: AppOverview, alerts: number, alertNotice: string) {
  const reasons: string[] = []
  const missing = [...view.issues, ...(alertNotice ? [alertNotice] : [])]
  function checkTraffic(name: string, label: string) {
    const rps = latest(view, name, 'rps')
    if (rps == null) missing.push(`${label}无近期流量样本`)
    if (rps != null && rps > 0 && ['error', 'p95'].some(k => latest(view, name, k) == null)) {
      missing.push(`${label}有流量，错误率或 P95 缺少近期样本`)
    }
    if ((latest(view, name, 'error') ?? 0) > 0) reasons.push(`${label}最近 5 分钟有 5xx 请求`)
  }
  if (overview.status === 'OFFLINE') return { title: '已下线', reasons, missing }
  if (alerts) reasons.push(`有 ${alerts} 条与当前发布对象匹配的活动告警`)
  for (const s of overview.services.filter(s => s.state !== 'NOT_RELEASED')) {
    if (s.state === 'UNKNOWN') missing.push(`${s.key} 工作负载状态未知`)
    else if (s.state !== 'READY') reasons.push(`${s.key} 工作负载未就绪${s.podIssues?.[0] ? ' · ' + s.podIssues[0] : ''}`)
    if (s.canary?.state === 'UNKNOWN') missing.push(`${s.key} 灰度状态未知`)
    else if (s.canary && s.canary.state !== 'READY') reasons.push(`${s.key} 灰度版本未就绪`)
    if (s.ingress?.conflicted) reasons.push(`${s.key} 网关入口冲突`)
  }
  for (const w of view.workloads) {
    const label = w.key + (w.canary ? '（灰度）' : '')
    const ready = latest(view, w.name, 'ready'), desired = latest(view, w.name, 'desired')
    if (ready != null && desired != null && ready < desired) reasons.push(`${label} 副本就绪 ${ready}/${desired}`)
    if (['cpu', 'memory', 'ready', 'desired', 'restarts'].some(k => latest(view, w.name, k) == null)) missing.push(`${label} 资源或副本指标不全`)
    if (w.http) checkTraffic(w.name, label + ' 服务 HTTP ')
  }
  if (view.workloads.some(w => w.ingress)) checkTraffic('@app', '网关入口')
  for (const d of overview.dependencies) {
    if (d.initStatus === 'FAILED') reasons.push(`${d.key} 初始化失败`)
    if (d.type !== 'EXTERNAL') {
      const status: Record<string,string> = { DEGRADED: '实例降级', FAILED: '实例异常', CREATING: '实例创建中', DELETING: '实例删除中', NO_INSTANCE: '缺少绑定的实例' }
      if (d.status && status[d.status]) reasons.push(`${d.key} · ${status[d.status]}`)
      else if (d.status !== 'READY') missing.push(`${d.key} 实例状态未知`)
    }
  }
  for (const d of view.dependencies) {
    if (d.status !== 'ENABLED') missing.push(`${d.key} · ${depCollection[d.status] ?? '采集状态未知'}`)
    else for (const def of d.metrics) {
      const value = latest(view, 'dep:' + d.instanceId, def.key)
      if (value == null) missing.push(`${d.key} · ${def.label}无近期样本`)
      else if (def.kind === 'STATE') {
        const state = stateValue(def, value)
        if (state.tone !== 'success') reasons.push(`${d.key} · ${def.label} · ${state.detail}`)
      }
    }
  }
  const title = !view.workloads.length ? '尚无线上工作负载'
    : reasons.length ? '存在异常' : missing.length ? '部分状态未知' : '运行健康'
  return { title, reasons, missing }
}
