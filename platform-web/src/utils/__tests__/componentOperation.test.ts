import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate } from 'node:timers/promises'
import type { K8sComponentOperation, K8sComponentUninstallPreview } from '../../types.ts'
import { componentOperationNotice, confirmComponentUninstall, pollComponentOperation } from '../componentOperation.ts'

const running: K8sComponentOperation = {
  id: 7, clusterId: 'c1', componentCode: 'prometheus-operator',
  action: 'UPGRADE', profile: 'MANAGEMENT', status: 'RUNNING',
}

const preview: K8sComponentUninstallPreview = {
  clusterId: 'c1', clusterName: '业务集群', componentCode: 'longhorn',
  releases: [{ namespace: 'longhorn-system', releaseName: 'platform-longhorn', chartCode: 'longhorn', chartVersion: '1' }],
  impact: '移除驱动', retained: '保留磁盘', confirmRelease: 'platform-longhorn', revision: 'a'.repeat(64),
}

test('确认使用服务端发布名，提交值只包含原始输入和预检版本', async () => {
  const calls: string[] = []
  const result = await confirmComponentUninstall('c1', 'longhorn', () => true, async (cluster, code) => {
    calls.push(cluster, code)
    return preview
  }, async view => {
    calls.push(view.clusterName, view.impact, view.retained, view.releases[0]!.namespace)
    return 'platform-longhorn'
  })
  assert.deepEqual(calls, ['c1', 'longhorn', '业务集群', '移除驱动', '保留磁盘', 'longhorn-system'])
  assert.deepEqual(result, { confirmRelease: 'platform-longhorn', uninstallRevision: preview.revision })
})

test('阻断、缺少版本、范围不符或探测期间切换集群都不能弹出确认', async () => {
  for (const invalid of [
    { ...preview, blockReason: '仍有业务卷' }, { ...preview, clusterId: 'other' },
    { ...preview, componentCode: 'other' }, { ...preview, revision: null }, { ...preview, releases: [] },
    { ...preview, confirmRelease: 'other' }, { ...preview, retained: null }, { ...preview, impact: null },
  ]) {
    await assert.rejects(confirmComponentUninstall('c1', 'longhorn', () => true, async () => invalid,
      async () => assert.fail('无效预检结果不能确认')), /业务卷|预检/)
  }
  let current = true
  await assert.rejects(confirmComponentUninstall('c1', 'longhorn', () => current, async () => {
    current = false
    return preview
  }, async () => assert.fail('切换集群后不能确认')), /集群/)
})

test('名称精确匹配，确认期间切换集群或撤权不能提交', async () => {
  for (const name of [' platform-longhorn', 'platform-longhorn ', 'PLATFORM-LONGHORN', '']) {
    await assert.rejects(confirmComponentUninstall('c1', 'longhorn', () => true,
      async () => preview, async () => name), /名称/)
  }
  let current = true
  await assert.rejects(confirmComponentUninstall('c1', 'longhorn', () => current, async () => preview, async () => {
    current = false
    return 'platform-longhorn'
  }), /集群/)
})

test('卸载区分部分完成、结果未知和清理警告，不影响其他成功操作', async () => {
  const op: K8sComponentOperation = { ...running, action: 'UNINSTALL', status: 'SUCCESS' }
  assert.equal(componentOperationNotice(op).type, 'success')
  const warning = componentOperationNotice({ ...op, message: '请核查节点标记' })
  assert.equal(warning.type, 'warning')
  assert.match(warning.message, /卸载.*节点标记/)
  const partial = await pollComponentOperation(async () => ({ ...op, status: 'PARTIAL' }))
  assert.match(componentOperationNotice(partial).message, /部分/)
  assert.match(componentOperationNotice({ ...op, status: 'UNKNOWN' }).message, /未知/)
})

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
