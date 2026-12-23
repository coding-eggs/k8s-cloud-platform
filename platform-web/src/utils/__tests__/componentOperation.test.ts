import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import type { K8sComponentOperation } from '../../types.ts'
import { componentOperationNotice, pollComponentOperation } from '../componentOperation.ts'

const running: K8sComponentOperation = {
  id: 7, clusterId: 'c1', componentCode: 'prometheus-operator',
  action: 'UPGRADE', profile: 'MANAGEMENT', status: 'RUNNING',
}

test('超过 15 分钟仍轮询，30 分钟后成功时显示离线节点提示', async t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] })
  let op = running
  const result = pollComponentOperation(async () => op)
  await setImmediate()
  t.mock.timers.tick(30 * 60_000)
  await setImmediate()
  op = { ...running, status: 'SUCCESS', message: '节点 gpu-node1 离线，恢复后请检查组件状态。' }
  t.mock.timers.tick(2000)
  const done = await result
  assert.equal(done, op)
  assert.equal(componentOperationNotice(done).type, 'success')
  assert.match(componentOperationNotice(done).message, /gpu-node1 离线/)
})

test('等待到期只提示未收到结果，后台失败时仍展示具体原因', async t => {
  t.mock.timers.enable({ apis: ['Date', 'setTimeout'] })
  const result = pollComponentOperation(async () => running)
  await setImmediate()
  t.mock.timers.tick(35 * 60_000)
  const notice = componentOperationNotice(await result)
  assert.equal(notice.type, 'warning')
  assert.match(notice.message, /35 分钟/)
  const failed = componentOperationNotice({ ...running, status: 'FAILED', message: '回滚失败' })
  assert.equal(failed.type, 'error')
  assert.match(failed.message, /回滚失败/)
})

test('撤权中止后停止轮询并提示未执行的 Release，不报 Helm 失败', async () => {
  const canceled: K8sComponentOperation = {
    ...running, status: 'CANCELED', message: 'lab-next 未执行（当前账号已无权管理集群组件），已停止后续操作',
    logTail: 'lab-first：成功\nlab-next：未执行 — 当前账号已无权管理集群组件',
  }
  const done = await pollComponentOperation(async () => canceled)
  assert.equal(done, canceled)
  const notice = componentOperationNotice(done)
  assert.equal(notice.type, 'warning')
  assert.match(notice.message, /lab-next 未执行.*无权/)
  assert.doesNotMatch(notice.message, /失败/)
})
