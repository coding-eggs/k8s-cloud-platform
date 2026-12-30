import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, reactive } from 'vue'
import { apiCodes } from '../../apiCodes.ts'
import { createResourceOptions, storageClassOptions, storageProblem, storageWarning } from '../resourceOptionScope.ts'
import { workloadSecretOptions } from '../../utils/secretUsage.ts'
import { canListSnapshots, restoreProblem, snapshotGate, snapshotProblem, snapshotStorageWarning } from '../../utils/volumeSnapshot.ts'

test('缺快照 API 时不查列表，已有的快照可在缺少快照类或驱动时继续读取', () => {
  const unavailable = { available: false, classes: [], storageClasses: [], reason: 'NO_CRD' }
  assert.equal(canListSnapshots(null), false)
  assert.equal(canListSnapshots(unavailable), false)
  assert.match(snapshotGate(unavailable), /snapshot.storage.k8s.io\/v1.*NFS CSI/)
  assert.equal(canListSnapshots({ ...unavailable, reason: 'NO_CLASS' }), true)
  assert.equal(canListSnapshots({ ...unavailable, reason: 'NFS 未安装' }), true)
  assert.equal(canListSnapshots({ ...unavailable, reason: '缺少 VolumeSnapshotClass', snapshotApiAvailable: true }), true)
  assert.equal(canListSnapshots({ ...unavailable, reason: '缺少 VolumeSnapshot', snapshotApiAvailable: false }), false)
})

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

test('工作负载按需加载自建凭据键名，不列出依赖中的专用键，切换空间或撤权清空', async () => {
  const perm = permission()
  perm.permissions = [apiCodes.secretList, apiCodes.secretGet]
  const target = reactive({ ...ctx })
  const calls: string[] = []
  let finish!: () => void
  const use = createResourceOptions(() => ({ ...target }), perm, async () => workloadSecretOptions([
    { name: 'app', purpose: 'REFERENCE' }, { name: 'config', purpose: 'GENERAL' },
    { name: 'db', purpose: 'DEPENDENCY' }, { name: 'changed', purpose: 'GENERAL' },
  ]), async (name, { namespace }) => {
    calls.push(name)
    if (name === 'app' && namespace === 'a') await new Promise<void>(resolve => { finish = resolve })
    return { name, namespace, type: 'Opaque', keys: [namespace + '-' + name],
      purpose: name === 'changed' ? 'BLOCKED' : name === 'app' ? 'REFERENCE' : 'GENERAL' }
  })
  const owner = effectScope()
  const { envSecretKeys, loadEnvSecretKeys, canListEnvKeys } = owner.run(use)!
  await flush()
  assert.equal(canListEnvKeys('db'), false)
  await loadEnvSecretKeys('db')
  await loadEnvSecretKeys('unknown')
  assert.deepEqual(calls, [])
  const pending = loadEnvSecretKeys('app')
  target.namespace = 'b'
  await flush()
  await loadEnvSecretKeys('app')
  finish()
  await pending
  await loadEnvSecretKeys('config')
  await loadEnvSecretKeys('changed')
  assert.deepEqual([...envSecretKeys], [['app', ['b-app']], ['config', ['b-config']]])
  perm.permissions = [apiCodes.secretList]
  assert.equal(envSecretKeys.size, 0)
  await flush()
  await loadEnvSecretKeys('app')
  assert.deepEqual(calls, ['app', 'app', 'config', 'changed'])
  owner.stop()
})

test('普通卷和投射卷共享键名候选，托管证书只可挂载，切换空间和撤权清空缓存', async () => {
  const perm = permission()
  perm.permissions = [apiCodes.secretList, apiCodes.secretGet]
  const target = reactive({ ...ctx })
  const calls: string[] = []
  const use = createResourceOptions(() => ({ ...target }), perm, async () => workloadSecretOptions([
    { name: 'api-key', purpose: 'REFERENCE' }, { name: 'cert', purpose: 'TLS' },
  ]), async (name, { namespace }) => {
    calls.push(name)
    return { name, namespace, type: 'Opaque', keys: ['key'],
      purpose: name === 'cert' ? 'TLS' : name === 'api-key' ? 'REFERENCE' : 'BLOCKED' }
  })
  const owner = effectScope()
  const volume = owner.run(use)!
  const projection = owner.run(use)!
  await flush()
  await volume.loadFileSecretKeys('api-key')
  await projection.loadFileSecretKeys('api-key')
  await projection.loadFileSecretKeys('cert')
  await volume.loadEnvSecretKeys('cert')
  await projection.loadFileSecretKeys('blocked')
  assert.deepEqual(calls, ['api-key', 'cert', 'blocked'])
  assert.deepEqual([...volume.fileSecretKeys], [['api-key', ['key']], ['cert', ['key']]])
  assert.equal(volume.envSecretKeys.size, 0)
  target.namespace = 'b'
  assert.equal(volume.fileSecretKeys.size, 0)
  await flush()
  await volume.loadFileSecretKeys('cert')
  perm.permissions = [apiCodes.secretList]
  assert.equal(projection.fileSecretKeys.size, 0)
  await projection.loadFileSecretKeys('cert')
  assert.equal(calls.length, 4)
  owner.stop()
})

test('按实际存储类提示，默认类也校验，其他 CSI 不受影响', async () => {
  const options = { loading: false, ...await storageClassOptions(ctx, permission(), {
    list: async () => [],
    availability: async () => [{ name: 'custom', isDefault: true, unavailableReason: 'Longhorn 未安装' }, { name: 'external' }],
  }) }
  assert.match(storageProblem(options), /默认存储类 custom.*Longhorn/)
  assert.match(storageProblem(options, 'custom'), /Longhorn/)
  assert.equal(storageProblem(options, 'external'), '')
  assert.match(storageProblem(options, 'removed'), /未找到/)
  assert.match(storageProblem({ ...options, loading: true }, 'external'), /正在检查/)
})

test('部分就绪只提示所选或默认存储类，硬拦原因优先于降级提示', async () => {
  const warning = 'NFS CSI 部分就绪（1/2），仍可使用。'
  const options = { loading: false, ...await storageClassOptions(ctx, permission(), {
    list: async () => [],
    availability: async () => [{ name: 'nfs', isDefault: true, warning }, { name: 'external' },
      { name: 'stopped', unavailableReason: '未就绪', warning }],
  }) }
  assert.equal(storageProblem(options), '')
  assert.match(storageWarning(options), /默认存储类 nfs.*部分就绪/)
  assert.equal(storageProblem(options, 'nfs'), '')
  assert.equal(storageWarning(options, 'nfs'), warning)
  assert.equal(storageWarning(options, 'external'), '')
  assert.equal(storageProblem(options, 'stopped'), '未就绪')
  assert.equal(storageWarning(options, 'stopped'), '')
  assert.equal(storageWarning({ ...options, loading: true }), '')
})

test('驱动部分就绪仍可创建和恢复快照，其他驱动不显示该提示', () => {
  const warning = '快照控制器部分就绪'
  const cap = { available: true, warning, classes: [{ name: 'snap', driver: 'nfs.csi.k8s.io' }],
    storageClasses: [{ name: 'nfs', provisioner: 'nfs.csi.k8s.io', snapshotClasses: ['snap'], warning },
      { name: 'external', provisioner: 'other', snapshotClasses: ['other'] }] }
  assert.equal(snapshotProblem(cap, { name: 'a', phase: 'Bound', storageClassName: 'nfs' }), '')
  assert.equal(restoreProblem(cap, { name: 'a', volumeSnapshotClassName: 'snap' }), '')
  assert.equal(snapshotStorageWarning(cap, 'nfs'), warning)
  assert.equal(snapshotStorageWarning(cap, 'external'), '')
  assert.equal(snapshotStorageWarning({ ...cap, available: false }, 'nfs'), '')
})

test('多个快照驱动并存时不能通过其他驱动的快照能力恢复不可用驱动上的卷', () => {
  const cap = { available: true, classes: [{ name: 'snap', driver: 'nfs.csi.k8s.io' }, { name: 'other', driver: 'other' }],
    storageClasses: [{ name: 'custom', provisioner: 'nfs.csi.k8s.io', snapshotClasses: [], unavailableReason: 'NFS 未安装' },
      { name: 'external', provisioner: 'other', snapshotClasses: ['other'] }] }
  assert.equal(snapshotProblem(cap, { name: 'a', phase: 'Bound', storageClassName: 'custom' }), 'NFS 未安装')
  assert.equal(restoreProblem(cap, { name: 'a', volumeSnapshotClassName: 'snap' }), 'NFS 未安装')
  assert.equal(restoreProblem(cap, { name: 'a', volumeSnapshotClassName: 'other' }), '')
})

test('租户与应用复制使用目标空间的存储类名称，平台管理保留完整列表', async () => {
  const perm = permission()
  const calls: string[] = []
  const api = {
    async list(target) { calls.push('list'); assert.deepEqual(target, { tenantId: 'tenant-a', clusterId: 'cluster-1' }); return [{ name: 'local' }] },
    async availability(target) { calls.push('options'); assert.deepEqual(target, ctx); return [{ name: 'nfs-csi' }] },
  }
  assert.deepEqual((await storageClassOptions(ctx, perm, api)).storageClasses, ['nfs-csi'])
  perm.permissions = []
  assert.deepEqual((await storageClassOptions(ctx, perm, api)).storageClasses, [])
  perm.permissions = [apiCodes.pvcList, apiCodes.clusterManage]
  perm.currentTenant = { tenantId: 'tenant-b' }
  assert.deepEqual((await storageClassOptions(ctx, perm, api)).storageClasses, [])
  perm.currentTenant = null
  assert.deepEqual((await storageClassOptions(ctx, perm, api)).storageClasses, ['local'])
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
