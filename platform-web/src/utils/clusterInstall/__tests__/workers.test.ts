import assert from 'node:assert/strict'
import test from 'node:test'
import { makeWorkerPlan, validateWorkers } from '../workers.ts'

const worker = { name: 'wk-2', ip: '10.0.0.2', sshUser: 'ops', sshPort: 2222 }
test('rejects ambiguous names, addresses, SSH parameters and duplicate claims', () => {
  for (const invalid of [
    { ...worker, name: 'UPPER' }, { ...worker, sshUser: 'ops{{x}}' }, { ...worker, ip: '1000.0.0.1' },
    { ...worker, sshPort: 0 },
  ]) assert.ok(validateWorkers([invalid]).length)
  assert.ok(validateWorkers([worker, { ...worker, name: 'other' }]).length)
  assert.deepEqual(validateWorkers([worker]), [])
})
test('bundle binds the worker entries to the registered target and includes operator instructions', () => {
  const entries = makeWorkerPlan('cluster-a', 'uid-a', [worker], 'merge-script')
  const plan = JSON.parse(entries.find(f => f.path === 'workers.json')!.content)
  assert.deepEqual(plan.workers, [worker])
  assert.equal(plan.clusterUid, 'uid-a')
  assert.ok(entries.some(f => f.path === 'worker_inventory.py'))
  assert.match(entries.find(f => f.path === 'README.md')!.content, /scale.yml/)
})
