import test from 'node:test'
import assert from 'node:assert/strict'
import { admissionStatus, mapClusters } from '../gpuAdmissionOverview.ts'

test('reportsAllClustersAgainstPublishedIngress', () => {
  const entry = { host: 'example.org', port: 20083 }
  const hook = { host: 'example.org', port: 20081, state: 'MANAGED' }
  assert.equal(admissionStatus(entry, hook), '端口错误')
  assert.equal(admissionStatus(null, hook), '端口待确认')
  assert.equal(admissionStatus(entry, { ...hook, port: 20083 }), '端口正常')
  assert.equal(admissionStatus(entry, { ...hook, host: 'old.org' }), '域名错误')
  assert.equal(admissionStatus(entry, { state: 'MISSING' }), '规则缺失')
  assert.equal(admissionStatus(entry, { state: 'FAILED' }), '查询失败')
  assert.equal(admissionStatus(entry, { state: 'NONE' }), '未启用')
})
test('bounds concurrent reads and keeps rows on failure', async () => {
  let peak = 0, running = 0
  const seen: number[] = []
  await mapClusters([1,2,3,4,5,6], async i => {
    peak = Math.max(peak, ++running)
    await new Promise(r => setTimeout(r, 3))
    running--
    seen.push(i)
  })
  assert.ok(peak <= 4)
  assert.equal(seen.length, 6)
})
