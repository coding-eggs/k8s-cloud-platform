import assert from 'node:assert/strict'
import test from 'node:test'
import { newServiceFlags, newSettingsFlags } from '../appFeatures.ts'

const service = { imageRepo: 'test', imageTag: '1', port: 8080 }

test('已有应用日志仍要单独检查追踪，关闭不受影响', () => {
  const logs = { ...service, otel: { logs: true } }
  const traced = { ...service, otel: { logs: true, language: 'java' } }
  const settings = { tracing: true }
  assert.deepEqual(newServiceFlags(logs, traced, settings), ['otel-collection'])
  assert.deepEqual(newServiceFlags(traced, logs, settings), [])
  const file = { ...service, otel: { ...traced.otel, logMode: 'file' as const } }
  assert.deepEqual(newServiceFlags(traced, file, settings), ['otel-logs'])
  assert.deepEqual(newServiceFlags(file, traced, settings).sort(), ['otel-collection', 'otel-logs'])
})

test('已有 L4 时首次绑定和更换 waypoint 仍要检查，退回 L4 不受影响', () => {
  const l4 = { mesh: { mode: 'l4' as const } }
  const l7 = { mesh: { mode: 'l7' as const, waypoint: 'first' } }
  assert.deepEqual(newSettingsFlags(l4, l7), ['ambient-mesh'])
  assert.deepEqual(newSettingsFlags(l7, { mesh: { mode: 'l7', waypoint: 'second' } }), ['ambient-mesh'])
  assert.deepEqual(newSettingsFlags(l7, l4), [])
  assert.deepEqual(newServiceFlags({ ...service, port: null }, service, l7), ['ambient-mesh'])
})

test('更换网关协议校验 routes，保留现值和关闭不拦截', () => {
  const live = { ...service, expose: 'gateway-http' }
  assert.deepEqual(newServiceFlags(live, { ...service, expose: 'gateway-tcp' }), ['routes'])
  assert.deepEqual(newServiceFlags(live, live), [])
  assert.deepEqual(newServiceFlags(live, service), [])
})
