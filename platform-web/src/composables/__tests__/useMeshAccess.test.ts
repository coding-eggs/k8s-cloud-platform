import assert from 'node:assert/strict'
import test from 'node:test'
import { effectScope, nextTick, reactive, ref } from 'vue'
import type { K8sComponentFlag, K8sGateway } from '../../types'
import { createClusterComponentState } from '../clusterComponentState.ts'
import { useMeshAccess, useMeshCollection } from '../useMeshAccess.ts'
import { useServiceWaypoints } from '../useServiceWaypoints.ts'

const ready: K8sComponentFlag = { available: true, missing: [] }
const warning = 'Istio 部分副本未就绪'
const partial = { ...ready, warning }
const blocked = { available: false, missing: ['Istio'], reason: '缺少 Istio', warning }

async function mount(t: test.TestContext) {
  const scope = effectScope()
  t.after(() => scope.stop())
  const cluster = ref('A')
  const apiIssue = ref('')
  const comp = scope.run(() => createClusterComponentState(cluster, {
    componentFlags: async id => {
      const mesh = id === 'A' ? partial : ready
      return { routes: mesh, 'ambient-mesh': mesh, 'service-mesh': mesh,
        'otel-collection': ready, 'metrics-charts': ready }
    },
    components: async () => [],
    refreshComponents: async () => [],
  }, () => true, () => true))!
  const access = useMeshAccess(comp, apiIssue)
  const collection = useMeshCollection(comp)
  await Promise.resolve()
  return { comp, cluster, apiIssue, access, collection }
}

test('部分副本就绪时 Gateway、路由和 Waypoint 可用，重复提示合并', async t => {
  const { access, comp } = await mount(t)
  assert.equal(access.routeReason.value, '')
  assert.equal(access.waypointReason.value, '')
  assert.equal(access.tracingReason.value, '')
  assert.equal(access.ambientNotice.value, warning)
  assert.equal(access.gatewayWarning.value, warning)
  comp.flags.value['ambient-mesh'] = { ...ready, warning: warning + '；ztunnel 部分可用' }
  assert.equal(access.gatewayWarning.value, warning + ' ztunnel 部分可用')
  comp.flags.value['ambient-mesh'] = partial
  assert.deepEqual(access.controllerAccess(false), { reason: '', notice: warning })
  assert.deepEqual(access.controllerAccess(false, true), { reason: '', notice: warning })
  comp.flags.value['otel-collection'] = { ...ready, warning: '采集器部分可用' }
  assert.equal(access.tracingReason.value, '')
  assert.equal(access.tracingWarning.value, '采集器部分可用')
  comp.flags.value['otel-collection'] = partial
  assert.equal(access.tracingWarning.value, '')
})

test('第三方控制器不受 Istio 降级或缺失影响，Gateway API 缺失仍阻断', async t => {
  const { access, comp, apiIssue } = await mount(t)
  assert.deepEqual(access.controllerAccess(true), { reason: '', notice: '' })
  comp.flags.value.routes = blocked
  assert.deepEqual(access.controllerAccess(true), { reason: '', notice: '' })
  assert.deepEqual(access.controllerAccess(false), { reason: blocked.reason, notice: blocked.reason })
  apiIssue.value = '缺少 Gateway API'
  assert.equal(access.controllerAccess(false).reason, apiIssue.value)
  comp.flags.value.routes = partial
  for (const [external, waypoint] of [[true, false], [false, false], [false, true]]) {
    assert.deepEqual(access.controllerAccess(external, waypoint), { reason: apiIssue.value, notice: apiIssue.value })
  }
  assert.equal(access.gatewayWarning.value, '')
  assert.equal(access.ambientNotice.value, warning)
})

test('追踪、Waypoint 与普通路由分别判断，阻断优先于降级', async t => {
  const { access, comp } = await mount(t)
  comp.flags.value['otel-collection'] = { ...blocked, reason: '缺少采集器' }
  assert.equal(access.tracingReason.value, '缺少采集器')
  assert.equal(access.tracingWarning.value, '')
  assert.equal(access.waypointReason.value, '')
  comp.flags.value['ambient-mesh'] = { ...blocked, reason: '缺少 ztunnel' }
  assert.equal(access.waypointReason.value, '缺少 ztunnel')
  assert.equal(access.ambientNotice.value, '缺少 ztunnel')
  assert.equal(access.tracingReason.value, '缺少 ztunnel')
  assert.equal(access.routeReason.value, '')
  assert.equal(access.routeWarning.value, warning)
})

test('网格与监控部分可用不暂停拓扑刷新，切换集群会清空旧提示', async t => {
  const { access, comp, cluster, collection } = await mount(t)
  comp.flags.value['metrics-charts'] = { ...ready, warning: '指标采集延迟' }
  assert.equal(collection.collectionIssue.value, '')
  assert.equal(collection.collectionNotice.value, warning + ' 指标采集延迟')
  comp.flags.value['metrics-charts'] = { ...blocked, reason: '监控不可用' }
  assert.equal(collection.collectionNotice.value, '监控不可用')
  assert.equal(collection.collectionIssue.value, '监控不可用')
  cluster.value = 'B'
  assert.equal(access.ambientWarning.value, '')
  assert.match(access.routeReason.value, /正在检查/)
  await Promise.resolve()
  assert.equal(access.routeReason.value, '')
  assert.equal(access.gatewayWarning.value, '')
  assert.equal(collection.collectionIssue.value, '')
  assert.equal(collection.collectionNotice.value, '')
})

test('应用和 Service 共享 Waypoint 候选，集群切换、权限变更和查询失败不会留下过期候选', async t => {
  const scope = effectScope()
  t.after(() => scope.stop())
  const context = reactive({ tenantId: 'owner', namespace: 'shop', clusterId: 'A' })
  const enabled = ref(true)
  const pending = Promise.withResolvers<K8sGateway[]>()
  const picker = scope.run(() => useServiceWaypoints(context, () => enabled.value, async ({ clusterId }) => {
    if (clusterId === 'A') return pending.promise
    if (clusterId === 'C') throw new Error('unavailable')
    return [
      { name: 'edge', gatewayClassName: 'istio' },
      { name: 'svc', gatewayClassName: 'istio-waypoint' },
      { name: 'pods', gatewayClassName: 'istio-waypoint', labels: { 'istio.io/waypoint-for': 'workload' } },
    ]
  }))!
  context.clusterId = 'B'
  await nextTick()
  pending.resolve([{ name: 'old', gatewayClassName: 'istio-waypoint' }])
  await nextTick()
  assert.deepEqual(picker.waypointUsable.value.map(r => r.name), ['svc'])
  assert.equal(picker.waypointLoaded.value, true)
  enabled.value = false
  await nextTick()
  assert.deepEqual(picker.waypointOptions.value, [])
  assert.equal(picker.waypointLoaded.value, false)
  context.clusterId = 'C'
  enabled.value = true
  await nextTick()
  assert.equal(picker.waypointFailed.value, true)
  assert.equal(picker.waypointLoaded.value, false)
})
