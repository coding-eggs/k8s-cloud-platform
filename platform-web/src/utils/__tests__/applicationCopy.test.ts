import test from 'node:test'
import assert from 'node:assert/strict'
import { copyBlockedReason, copyChecklistRows, copyConfigSection, copyRequest, pendingCopy, matchesCopy, targetKey } from '../../components/app-release/applicationCopy.ts'

const target = { clusterId: 'production', clusterName: '生产', namespace: 'orders' }
const inputs = { appId: 'source', tenantId: 'tenant-a', releaseNo: 7, name: 'orders', target }
function session() {
  const values = new Map<string, string>()
  return { getItem: (k: string) => values.get(k) ?? null, setItem: (k: string, v: string) => { values.set(k, v) },
    removeItem: (k: string) => { values.delete(k) } }
}

test('timeout or reopened dialog retries the same confirmed payload', () => {
  const store = session()
  const first = copyRequest(inputs, store)
  assert.deepEqual(copyRequest({ ...inputs, name: ' orders ' }, store).payload, first.payload)
  assert.equal(first.payload.targetClusterId, 'production')
  assert.equal(first.payload.targetNamespace, 'orders')
  assert.equal(first.payload.releaseNo, 7)
  assert.notEqual(copyRequest({ ...inputs, releaseNo: 8 }, store).payload.requestId, first.payload.requestId)
  first.complete()
  assert.notEqual(copyRequest(inputs, store).payload.requestId, first.payload.requestId)
})

test('equal namespaces on different clusters select distinct targets and requests', () => {
  const other = { ...target, clusterId: 'staging' }
  const store = session()
  assert.notEqual(targetKey(target), targetKey(other))
  assert.notEqual(copyRequest(inputs, store).payload.requestId, copyRequest({ ...inputs, target: other }, store).payload.requestId)
})

test('recover the exact uncertain request after live advances, including reopening the dialog', () => {
  const store = session()
  const first = copyRequest(inputs, store)
  first.uncertain()
  const old = pendingCopy(inputs.appId, inputs.tenantId, store)!
  assert.deepEqual(old, first.payload)
  assert.equal(matchesCopy(old, inputs), true)
  assert.equal(matchesCopy(old, { ...inputs, releaseNo: 8 }), false)
  assert.equal(matchesCopy(old, { ...inputs, name: 'different' }), false)
  assert.equal(matchesCopy(old, { ...inputs, target: { ...target, clusterId: 'another' } }), false)
  assert.equal(pendingCopy(inputs.appId, 'other-tenant', store), undefined)
  first.complete()
  assert.equal(pendingCopy(inputs.appId, inputs.tenantId, store), undefined)
})

test('wait for a live version, offline recovery and canary completion', () => {
  assert.match(copyBlockedReason(true, 'DRAFT', 0, false, false), /未发布/)
  assert.match(copyBlockedReason(true, 'OFFLINE', 8, false, false), /下线/)
  assert.match(copyBlockedReason(true, 'READY', 8, true, false), /灰度/)
  assert.match(copyBlockedReason(true, 'FAILED', 8, false, false), /失败/)
  assert.match(copyBlockedReason(true, 'INTERRUPTED', 8, false, false), /中断/)
  assert.match(copyBlockedReason(false, 'READY', 8, false, false), /权限/)
  assert.equal(copyBlockedReason(true, 'READY', 8, false, false), '')
})

test('shared dependencies have one binding action and keep all service references', () => {
  const dep = { serviceKey: 'orders', path: 'env[DB].value', kind: 'DEPENDENCY', logicalName: 'db', required: true }
  const secret = { ...dep, kind: 'SECRET', path: 'env[AUTH].secretName', slotId: '@copy-1' }
  const rows = copyChecklistRows([dep, { ...dep, serviceKey: 'jobs' }, secret, { ...secret, serviceKey: 'jobs', slotId: '@copy-2' }])
  assert.equal(rows.length, 3)
  assert.deepEqual(rows[0]?.locations, ['orders · env[DB].value', 'jobs · env[DB].value'])
})

test('checklist opens the editor section owning each field', () => {
  assert.equal(copyConfigSection('env[URL].value'), 'env')
  assert.equal(copyConfigSection('configFiles[/etc/app.yml].content'), 'files')
  assert.equal(copyConfigSection('volumes[credentials].secret.secretName'), 'volumes')
  assert.equal(copyConfigSection('nodeSelector'), 'scheduling')
  assert.equal(copyConfigSection('expose'), 'basic')
})
