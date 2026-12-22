import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, reactive } from 'vue'
import { apiCodes } from '../../apiCodes.ts'
import { createResourceOptions, storageClassNames } from '../resourceOptionScope.ts'

const ctx = { tenantId: 'tenant-a', clusterId: 'cluster-1', namespace: 'a' }
function permission() {
  return reactive({
    ready: true,
    currentTenant: { tenantId: 'tenant-a' } as { tenantId: string } | null,
    permissions: [apiCodes.pvcList] as string[],
    has(code: string) { return this.permissions.includes(code) },
  })
}
const flush = () => new Promise<void>(resolve => setImmediate(resolve))

test('租户与应用复制使用目标空间的存储类名称，平台管理保留完整列表', async () => {
  const perm = permission()
  const calls: string[] = []
  const api = {
    async list(target) { calls.push('list'); assert.deepEqual(target, { tenantId: 'tenant-a', clusterId: 'cluster-1' }); return [{ name: 'local' }] },
    async options(target) { calls.push('options'); assert.deepEqual(target, ctx); return ['nfs-csi'] },
  }
  assert.deepEqual(await storageClassNames(ctx, perm, api), ['nfs-csi'])
  perm.permissions = []
  assert.deepEqual(await storageClassNames(ctx, perm, api), [])
  perm.permissions = [apiCodes.pvcList, apiCodes.clusterManage]
  perm.currentTenant = { tenantId: 'tenant-b' }
  assert.deepEqual(await storageClassNames(ctx, perm, api), [])
  perm.currentTenant = null
  assert.deepEqual(await storageClassNames(ctx, perm, api), ['local'])
  assert.deepEqual(calls, ['options', 'list'])
})

test('编辑器之间只拉一次，关闭首个编辑器仍能更新，最后一个关闭时清空', async () => {
  const perm = permission()
  const target = reactive({ ...ctx })
  const calls: string[] = []
  const use = createResourceOptions(() => ({ ...target }), perm, async t => {
    calls.push(t.namespace)
    return { secrets: [t.namespace] }
  })
  const a = effectScope(), b = effectScope()
  const { options } = a.run(use)!
  b.run(use)
  await flush()
  assert.deepEqual(calls, ['a'])
  a.stop()
  target.namespace = 'b'
  assert.deepEqual(options.secrets, [])
  await flush()
  assert.deepEqual(options.secrets, ['b'])
  b.stop()
  assert.deepEqual(options.secrets, [])
  target.namespace = 'c'
  await flush()
  assert.deepEqual(calls, ['a', 'b'])
  const c = effectScope()
  c.run(use)
  await flush()
  assert.deepEqual(options.secrets, ['c'])
  c.stop()
})

test('权限未就绪和切租户期间清空旧下拉，迟到回包不能覆盖新上下文', async () => {
  const perm = permission()
  const target = reactive({ ...ctx })
  const calls: string[] = []
  let finish!: () => void
  const use = createResourceOptions(() => ({ ...target }), perm, async t => {
    calls.push(t.tenantId)
    if (t.tenantId === 'tenant-a') await new Promise<void>(resolve => { finish = resolve })
    return { secrets: perm.has(apiCodes.pvcList) ? [t.tenantId] : [] }
  })
  const owner = effectScope()
  const { options } = owner.run(use)!
  await flush()
  perm.ready = false
  perm.currentTenant = { tenantId: 'tenant-b' }
  perm.ready = true
  await flush()
  assert.deepEqual(options.secrets, [])
  assert.deepEqual(calls, ['tenant-a'])
  target.tenantId = 'tenant-b'
  await flush()
  finish()
  await flush()
  assert.deepEqual(options.secrets, ['tenant-b'])
  perm.permissions = []
  assert.deepEqual(options.secrets, [])
  await flush()
  assert.deepEqual(options.secrets, [])
  owner.stop()
})
