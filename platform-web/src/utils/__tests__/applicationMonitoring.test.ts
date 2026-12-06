import test from 'node:test'
import assert from 'node:assert/strict'
import { canListAlerts } from '../../apiCodes.ts'
import { health, latest, dependencyDisplay, stateHistory, stateValue, countSummary, type MonitorView } from '../../components/app-release/monitoring.ts'
import type { AppOverview } from '../../types'

test('monitor and release timeline accept either alert list permission, excluding unrelated grants', () => {
  for (const codes of [['platform:alert:read'], ['tenant:alert:list'], ['tenant:alert:list', 'platform:alert:read']]) {
    assert.equal(canListAlerts(code => codes.includes(code)), true)
  }
  assert.equal(canListAlerts(code => code === 'platform:alert:test'), false)
  assert.equal(canListAlerts(() => false), false)
})

function fixture() {
  const view: MonitorView = { start: 400, end: 4000, step: 30, issues: [], releases: [], objects: [], dependencies: [],
    workloads: [{ key: 'api', name: 'shop-api', canary: false, http: true, ingress: true }], data: {} }
  const overview = { status: 'READY', services: [{key: 'api', state: 'READY'}], dependencies: [] } as unknown as AppOverview
  view.data['shop-api'] = Object.fromEntries(['ready', 'desired', 'cpu', 'memory', 'restarts', 'rps'].map(k => [k, [{ts: 4000, value: 0}]]))
  view.data['@app'] = { rps: [{ ts: 4000, value: 0 }] }
  return { view, overview }
}

const es = { key: 'health', label: '集群状态', kind: 'STATE', unit: '1/0', goodWhenNonZero: true }
const win = { start: 0, end: 120, step: 30 }
const samples = (...values: number[]) => values.map((value, i) => ({ ts: 30 * i, value }))

test('dependency metrics dispatch by semantics including RabbitMQ messages and alarms', () => {
  for (const key of ['health', 'up', 'alarms']) assert.equal(dependencyDisplay({ ...es, key }), 'state')
  for (const key of ['unassigned', 'urp', 'offline', 'connections', 'ready', 'unacked'])
    assert.equal(dependencyDisplay({ ...es, key, kind: 'CHART' }), 'bar')
  for (const key of ['search','memory','latency','commands','qps','xact','messages_in','heap','http','http_rt','req','insert_rows'])
    assert.equal(dependencyDisplay({ ...es, key, kind: 'STAT' }), 'line')
})

test('status changes are deduplicated and newest first, with recovery only after observed failures', () => {
  const history = stateHistory(es, samples(1, -1, -2, -2, 1), win)
  assert.deepEqual(history.events.map(e => [e.ts, e.label]), [[120,'恢复健康'], [60,'异常'], [30,'告警']])
  assert.match(history.events[1]!.detail, /主分片/)
  assert.equal(stateHistory(es, samples(1,1,1,1,1), win).summary, '持续健康，期间无状态变更')
  assert.equal(stateValue(es, 0).label, '非健康')
  assert.equal(stateValue(es, undefined).label, '无数据')
  assert.equal(stateValue({...es, key:'up'}, 0).label, '异常')
  const alarm = { ...es, key: 'alarms', goodWhenNonZero: false }
  assert.equal(stateValue(alarm, 0).tone, 'success')
  assert.equal(stateHistory(alarm, samples(0,1,2,2,0), win).events.length, 3)
})

test('missing intervals never imply continuous health, recovery or full assignment', () => {
  const gap = [{ts:0,value:-2}, {ts:90,value:1}]
  const history = stateHistory(es, gap, win)
  assert.ok(history.events.some(e => e.label === '无数据'))
  assert.ok(!history.events.some(e => e.label === '恢复健康'))
  assert.equal(stateHistory(es, [], win).events.length, 0)
  assert.match(stateHistory(es, [], win).summary, /没有采样/)
  assert.equal(countSummary('unassigned', samples(0,0,0,0,0), win), '全部分片已分配')
  assert.match(countSummary('unassigned', samples(0,0), win), /缺失/)
  assert.equal(countSummary('unassigned', samples(0,1,0), win), '')
  assert.equal(countSummary('unassigned', [], win), '')
})

test('health summary follows current dependency severity and ignores historical failures', () => {
  const { view, overview } = fixture()
  view.dependencies = [{ key: 'search', instanceId: 'es', status: 'ENABLED', metrics: [es] }]
  const points = [{ ts: 3970, value: -2 }]
  view.data['dep:es'] = { health: points }
  assert.match(health(view, overview, 0, '').reasons[0]!, /主分片未分配/)
  points.push({ ts: 4000, value: -1 })
  assert.match(health(view, overview, 0, '').reasons[0]!, /副本分片未分配/)
  points[1]!.value = 1
  assert.equal(health(view, overview, 0, '').title, '运行健康')
})

test('idle traffic is zero, missing and stale samples are unknown', () => {
  const {view, overview} = fixture()
  assert.equal(health(view,overview,0,'').title, '运行健康')
  view.data['@app']!.rps = [{ ts: 3500, value: 0 }]
  assert.equal(latest(view,'@app','rps'), undefined)
  assert.equal(health(view,overview,0,'').title, '部分状态未知')
})

test('active traffic needs error rate and latency on each layer', () => {
  const {view, overview} = fixture()
  for (const subject of ['@app', 'shop-api']) view.data[subject]!.rps = [{ ts: 4000, value: 5 }]
  assert.equal(health(view,overview,0,'').missing.filter(s => s.includes('有流量')).length, 2)
  view.data['shop-api']!.error = [{ ts: 4000, value: 2 }]
  assert.equal(health(view,overview,0,'').title, '存在异常')
})

test('late alert query, external dependencies and offline status are distinguishable', () => {
  const {view, overview} = fixture()
  assert.equal(health(view,overview,0,'正在读取活动告警').title, '部分状态未知')
  view.dependencies.push({key:'upstream', status:'EXTERNAL', metrics:[]})
  assert.equal(health(view,overview,0,'').title, '部分状态未知')
  assert.equal(health(view,overview,1,'').title, '存在异常')
  overview.status = 'OFFLINE'
  assert.equal(health(view,overview,1,'').title, '已下线')
})
