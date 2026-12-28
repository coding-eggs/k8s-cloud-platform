import assert from 'node:assert/strict'
import { test } from 'node:test'
import * as labels from '../labels.ts'
import type { PlatformOverview } from '@/types/overview'

const healthy = {
  clusters: { connected: 2, unavailable: 0, unavailableNames: [] },
  applications: { total: 0, byStatus: {} },
  alertsFiring: { total: 0, byStatus: {}, byNamespace: [] },
} satisfies Pick<PlatformOverview, 'clusters' | 'applications' | 'alertsFiring'>

test('旧响应和已确认的零值不提示缺数，全部集群离线时沿用连接状态提示', () => {
  assert.equal(labels.platformOverviewNotice(healthy), '')
  assert.equal(labels.platformOverviewNotice(null), '')
  assert.equal(labels.platformOverviewNotice({
    clusters: { connected: 0, unavailable: 1, unavailableNames: ['A'] },
    applications: null, alertsFiring: null,
  }), '')
})

test('中间件不完整时明确标出排除的集群，不能暗示其他资源也被排除', () => {
  const warning = labels.platformOverviewNotice({
    ...healthy, clusters: { ...healthy.clusters, middlewareUnavailableNames: ['甲', '乙'] },
  })
  assert.match(warning, /甲、乙/)
  assert.match(warning, /中间件/)
  assert.match(warning, /未计入/)
  assert.doesNotMatch(warning, /应用|告警/)
})

test('单项和多项查询失败均提示对应卡片，不显示异常原文', () => {
  const apps = labels.platformOverviewNotice({ ...healthy, applications: null })
  assert.match(apps, /应用/)
  assert.doesNotMatch(apps, /告警/)
  const alerts = labels.platformOverviewNotice({ ...healthy, alertsFiring: null })
  assert.match(alerts, /告警/)
  assert.doesNotMatch(alerts, /应用/)
  const both = labels.platformOverviewNotice({ ...healthy, applications: null, alertsFiring: null })
  assert.match(both, /应用/)
  assert.match(both, /告警/)
})

test('中间件卡片只定位计入了统计的空间，仍能通过 Pod 卡片定位其他集群', () => {
  const row = { namespace: 'demo', running: 2, pending: 0, succeeded: 0, abnormal: 0, unhealthyWorkloads: 0 }
  const rows = [
    { ...row, clusterId: 'A', middlewareNormal: 0, middlewareAbnormal: 0, middlewareProcessing: 0 },
    { ...row, clusterId: 'B', middlewareNormal: 1, middlewareAbnormal: 1, middlewareProcessing: 1 },
  ]
  const segment = { label: '总数', value: 3, tone: 'info' as const }
  assert.deepEqual(labels.nsTargetsOf('middleware', segment, rows)?.map(t => [t.clusterId, t.count]), [['B', 3]])
  assert.deepEqual(labels.nsTargetsOf('pod', segment, rows)?.map(t => t.clusterId), ['A', 'B'])
})
