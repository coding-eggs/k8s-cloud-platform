import assert from 'node:assert/strict'
import test from 'node:test'
import { setImmediate as settle } from 'node:timers/promises'
import { effectScope, ref } from 'vue'
import { useVolumeSnapshotCluster } from '../useVolumeSnapshotCluster.ts'

const crd = (resource: string, version = 'v1') => ({
  name: resource + '.snapshot.storage.k8s.io', servedVersions: [version],
})
const classes = crd('volumesnapshotclasses')
const contents = crd('volumesnapshotcontents')
const snapshots = crd('volumesnapshots')
const full = [classes, contents, snapshots]

function mount(t: test.TestContext, resources = full) {
  const scope = effectScope()
  t.after(() => scope.stop())
  const id = ref<string | null>('A')
  const calls: string[] = []
  const api = {
    crds: async (cluster: string) => { calls.push('probe-' + cluster); return resources },
    listClasses: async ({ clusterId }: { clusterId: string }) => {
      calls.push('classes-' + clusterId)
      return [{ name: clusterId, driver: 'other.csi.example' }]
    },
    listContents: async ({ clusterId }: { clusterId: string }) => {
      calls.push('contents-' + clusterId)
      return [{ name: clusterId, orphan: true }]
    },
  }
  const page = scope.run(() => useVolumeSnapshotCluster(id, api))!
  return { ...page, id, api, calls }
}

test('未提供快照 v1 API 时，首屏和刷新只探测一次，给出安装指引', async t => {
  const page = mount(t, [crd('volumesnapshotclasses', 'v1beta1'), crd('other')])
  await settle()
  assert.deepEqual(page.calls, ['probe-A'])
  assert.match(page.warning.value, /未提供卷快照 API.*snapshot-controller.*可使用.*NFS CSI/)
  assert.match(page.classEmpty.value, /未启用/)
  assert.match(page.contentEmpty.value, /未启用/)
  page.refresh()
  page.refresh()
  await settle()
  assert.deepEqual(page.calls, ['probe-A', 'probe-A'])
})

test('仅查询提供 v1 的资源，缺少 VolumeSnapshot 时保留内容但不标孤儿', async t => {
  const page = mount(t, [contents])
  await settle()
  assert.deepEqual(page.calls, ['probe-A', 'contents-A'])
  assert.match(page.classEmpty.value, /未启用/)
  assert.match(page.warning.value, /VolumeSnapshotClass.*无法判断.*孤儿/)
  assert.equal(page.contents.value[0].orphan, null)
  page.api.crds = async () => [classes, snapshots]
  page.refresh()
  await settle()
  assert.deepEqual(page.calls, ['probe-A', 'contents-A', 'classes-A'])
  assert.match(page.contentEmpty.value, /未启用/)
  assert.equal(page.contents.value.length, 0)
  assert.equal(page.classes.value[0].driver, 'other.csi.example')
})

test('探测失败不猜测缺失、不请求列表，重试成功后保留第三方 CSI 和孤儿标志', async t => {
  const page = mount(t)
  page.api.crds = async () => { throw new Error('unreachable') }
  await settle()
  assert.deepEqual(page.calls, [])
  assert.match(page.warning.value, /无法确认.*刷新重试/)
  assert.doesNotMatch(page.warning.value, /安装/)
  assert.match(page.contentEmpty.value, /探测失败/)
  page.api.crds = async () => full
  page.refresh()
  await settle()
  assert.equal(page.warning.value, '')
  assert.equal(page.contents.value[0].orphan, true)
  assert.equal(page.classes.value[0].driver, 'other.csi.example')
})

test('列表读取失败与空列表分别提示，另一项仍可查看', async t => {
  const page = mount(t)
  page.api.listClasses = async () => { throw new Error('forbidden') }
  await settle()
  assert.match(page.classEmpty.value, /加载失败/)
  assert.equal(page.contents.value.length, 1)
  page.api.listClasses = async () => []
  page.api.listContents = async () => { throw new Error('unreachable') }
  page.refresh()
  await settle()
  assert.match(page.classEmpty.value, /没有快照类/)
  assert.match(page.contentEmpty.value, /加载失败/)
  assert.equal(page.warning.value, '')
})

test('切换集群同步清空，过期探测不会请求列表或覆盖新集群', async t => {
  const page = mount(t)
  await settle()
  const probe = Promise.withResolvers<typeof full>()
  page.api.crds = async id => id === 'B' ? probe.promise : []
  page.id.value = 'B'
  assert.equal(page.classes.value.length, 0)
  assert.equal(page.contents.value.length, 0)
  await settle()
  page.id.value = 'C'
  await settle()
  probe.resolve(full)
  await settle()
  assert.deepEqual(page.calls, ['probe-A', 'classes-A', 'contents-A'])
  assert.match(page.warning.value, /未提供卷快照 API/)
  assert.equal(page.loading.value, false)
})

test('同一轮选择只探测最终集群，切换后不展示迟到的列表', async t => {
  const page = mount(t)
  const old = Promise.withResolvers<{ name: string; orphan: boolean }[]>()
  page.api.listContents = async ({ clusterId }) => clusterId === 'B' ? old.promise : []
  page.id.value = 'B'
  await settle()
  assert.deepEqual(page.calls, ['probe-B', 'classes-B'])
  page.id.value = 'C'
  await settle()
  old.resolve([{ name: 'B', orphan: true }])
  await settle()
  assert.equal(page.classes.value[0].name, 'C')
  assert.deepEqual(page.contents.value, [])
  assert.match(page.contentEmpty.value, /没有快照内容/)
  page.id.value = null
  assert.equal(page.classes.value.length, 0)
  assert.equal(page.loading.value, false)
  assert.match(page.classEmpty.value, /选择集群/)
})
