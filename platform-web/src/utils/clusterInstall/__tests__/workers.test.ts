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
  assert.equal(entries.find(f => f.path === 'worker_inventory.py')!.content, 'merge-script')
  const readme = entries.find(f => f.path === 'README.md')!.content
  assert.match(readme, /facts\.yml.*scale\.yml --limit/)
  assert.match(readme, /--apply.*控制面身份/)
})

test('worker instructions explain automatic WSL detection and the scope of both registration labels', () => {
  const entries = makeWorkerPlan('cluster-a', 'uid-a', [worker], 'merge-script')
  const readme = entries.find(f => f.path === 'README.md')!.content
  assert.match(readme, /预览.*--apply.*Ansible.*SSH/)
  assert.match(readme, /普通 Linux 节点沿用原配置/)
  assert.match(readme, /探测失败或配置冲突.*保留原 inventory/)
  assert.match(readme, /仅对 WSL 节点.*--node-labels.*首次注册/)
  assert.ok(readme.includes('nvidia.com/gpu.deploy.driver=false'))
  assert.ok(readme.includes('nvidia.com/gpu.deploy.container-toolkit=false'))
  assert.match(readme, /不会声明节点有 GPU.*不会安装 Toolkit/)
  assert.match(readme, /kubeadm join.*不会自动添加/)
})
