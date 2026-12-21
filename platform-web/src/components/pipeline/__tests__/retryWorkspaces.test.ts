import test from 'node:test'
import assert from 'node:assert/strict'
import { createRetryWorkspaces } from '../retryWorkspaces.ts'

const available = { count: 1, totalBytes: 10, items: [{ name: 'ws', sizeBytes: 10 }] }
const deleting = { count: 0, totalBytes: 0, items: [], deletingCount: 1 }

test('提交清理后复查，释放中的卷不能再次清理', async () => {
  let cleared = 0
  const ws = createRetryWorkspaces({
    retryWorkspaces: async () => cleared ? deleting : available,
    clearRetryWorkspaces: async (...args) => {
      assert.deepEqual(args, ['cluster', 'ns', 'tenant'])
      cleared++
    },
  }, 'cluster', 'ns', 'tenant')
  await ws.refresh()
  assert.deepEqual(await Promise.all([ws.clear(), ws.clear()]), [true, false])
  assert.deepEqual(ws.state.data, deleting)
  assert.equal(await ws.clear(), false)
  assert.equal(cleared, 1)
})

test('清理后复查失败时不保留旧数量，用户可以重新查询', async () => {
  let reads = 0
  const ws = createRetryWorkspaces({
    retryWorkspaces: async () => {
      if (++reads === 2) throw Error('timeout')
      return reads === 1 ? available : deleting
    },
    clearRetryWorkspaces: async () => {},
  }, 'cluster', 'ns')
  await ws.refresh()
  await ws.clear()
  assert.equal(ws.state.data, null)
  await ws.refresh()
  assert.deepEqual(ws.state.data, deleting)
})

test('切换命名空间后，较晚返回的旧请求只更新之前的状态', async () => {
  const pending = Promise.withResolvers<typeof available>()
  const api = {
    retryWorkspaces: async (_cluster: string, ns: string) => ns === 'old' ? pending.promise : deleting,
    clearRetryWorkspaces: async () => {},
  }
  const old = createRetryWorkspaces(api, 'cluster', 'old')
  const oldQuery = old.refresh()
  const current = createRetryWorkspaces(api, 'cluster', 'current')
  await current.refresh()
  pending.resolve(available)
  await oldQuery
  assert.deepEqual(current.state.data, deleting)
})
