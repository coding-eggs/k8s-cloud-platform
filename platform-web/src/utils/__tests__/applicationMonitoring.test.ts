import test from 'node:test'
import assert from 'node:assert/strict'
import { health, latest, type MonitorView } from '../../components/app-release/monitoring.ts'
import type { AppOverview } from '../../types'

function fixture() {
  const view: MonitorView = { start: 400, end: 4000, step: 30, issues: [], releases: [], objects: [], dependencies: [],
    workloads: [{ key: 'api', name: 'shop-api', canary: false, http: true, ingress: true }], data: {} }
  const overview = { status: 'READY', services: [{key: 'api', state: 'READY'}], dependencies: [] } as unknown as AppOverview
  view.data['shop-api'] = Object.fromEntries(['ready', 'desired', 'cpu', 'memory', 'restarts', 'rps'].map(k => [k, [{ts: 4000, value: 0}]]))
  view.data['@app'] = { rps: [{ ts: 4000, value: 0 }] }
  return { view, overview }
}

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
