import { test } from 'node:test'
import assert from 'node:assert/strict'
import { applyGpuPlacement, gpuPayloadFor, gpuQuantityError, mergeGpuResources, podGpuKeys, setContainerGpu, workloadGpuDemand } from '../workloadGpu.ts'
import type { ApprovedGpuSpec, PodTemplate } from '../../api/workloadGpu.ts'

const key = 'deviceclass.resource.kubernetes.io/rtx-4090-24gb'
const base: ApprovedGpuSpec = {
  specId: 'rtx-4090-24gb', product: 'RTX-4090', nominalGb: 24, resourceKey: key,
  mode: 'DRA', hard: 1, used: 1, remaining: 0,
  officialStatuses: ['UNLISTED'], validationStatuses: ['PASSED'],
}
test('direct DRA limits preserve user placement and other resources', () => {
  const spec = { nodeSelector: { team: 'x' }, containers: [
    {name:'main', image:'demo', resources:{limits:{[key]:1,cpu:2},requests:{[key]:1}}}
  ] }
  const t: PodTemplate = { spec }
  applyGpuPlacement(t,base)
  applyGpuPlacement(t,base)
  assert.equal(t.spec.tolerations?.length,1)
  assert.deepEqual(spec.nodeSelector,{team:'x'})
  assert.equal(t.spec.affinity,undefined)
  assert.deepEqual(podGpuKeys(t), [key])
  assert.throws(() => applyGpuPlacement(t,{...base,resourceKey:'other'}))
})
test('direct DRA quantities must be positive integers', () => {
  assert.ok(gpuQuantityError({limits:{[key]:0}},key))
  assert.ok(gpuQuantityError({limits:{[key]:1},requests:{[key]:2}},key))
  assert.equal(gpuQuantityError({limits:{[key]:2}},key),'')
})

const other = { ...base, specId: 'a100-80gb', resourceKey: 'deviceclass.resource.kubernetes.io/a100-80gb' }
function template(): PodTemplate {
  return { labels: { team: 'gpu' }, spec: {
    containers: [{ name: 'main', image: 'app', resources: { limits: { cpu: 2 } } }, { name: 'worker', image: 'worker' }],
    initContainers: [{ name: 'init', image: 'init' }],
  } }
}

test('初始化容器可独立用卡，取消后不向主容器或 Pod 留下 GPU 配置', () => {
  const t = template()
  const init = t.spec.initContainers![0]!
  setContainerGpu(t, init, base)
  const preview = gpuPayloadFor(t, [base]).template!
  assert.deepEqual(preview.spec.initContainers![0]!.resources, { requests: { [key]: 1 }, limits: { [key]: 1 } })
  assert.deepEqual(t.spec.containers[0]!.resources, { limits: { cpu: 2 } })
  assert.equal(preview.labels?.['platform.io/gpu-spec'], base.specId)
  assert.equal(preview.spec.tolerations?.length, 1)
  setContainerGpu(t, init, null)
  assert.deepEqual(podGpuKeys(t), [])
  assert.deepEqual(gpuPayloadFor(t, []).template?.labels, { team: 'gpu' })
  assert.equal(t.spec.tolerations, undefined)
})

test('主容器、其他普通容器和初始化容器分别配置和取消，同一 Pod 只用一个规格', () => {
  const t = template()
  const [main, worker] = t.spec.containers
  const init = t.spec.initContainers![0]!
  setContainerGpu(t, worker!, base, 2)
  setContainerGpu(t, main!, base)
  setContainerGpu(t, init, base, 3)
  assert.deepEqual(podGpuKeys(t), [key])
  assert.throws(() => setContainerGpu(t, worker!, other), /同一 Pod/)
  setContainerGpu(t, main!, null)
  assert.deepEqual(main!.resources?.limits, { cpu: 2 })
  assert.equal(worker!.resources?.limits?.[key], 2)
  assert.equal(init.resources?.limits?.[key], 3)
  t.spec.initContainers = []
  setContainerGpu(t, worker!, other)
  assert.deepEqual(worker!.resources, { requests: { [other.resourceKey]: 2 }, limits: { [other.resourceKey]: 2 } })
  t.spec.containers.pop()
  assert.deepEqual(podGpuKeys(t), [])
})

test('编辑已有的 GPU 和 CPU 互不覆盖，混用规格和未获批规格不得提交', () => {
  const t = template()
  const main = t.spec.containers[0]!
  main.resources = { limits: { cpu: 2, [key]: 1 } }
  assert.deepEqual(podGpuKeys(t, main), [])
  assert.match(gpuPayloadFor(t, []).error, /无法核验/)
  assert.throws(() => setContainerGpu(t, main, base, 1.5), /正整数/)
  setContainerGpu(t, main, base, 2)
  assert.deepEqual(main.resources.limits, { cpu: 2, [key]: 2 })
  main.resources = mergeGpuResources({ limits: { cpu: 4 }, requests: { memory: 1024 } }, main.resources)
  assert.deepEqual(main.resources, { requests: { memory: 1024, [key]: 2 }, limits: { cpu: 4, [key]: 2 } })
  t.spec.initContainers![0]!.resources = { limits: { [other.resourceKey]: 1 } }
  assert.match(gpuPayloadFor(t, [base,other]).error, /同一种/)
})

const quota = { ...base, hard: 3, remaining: 2 }
function gpuContainer(name: string, cards: number, restartPolicy?: string) {
  return { name, restartPolicy, resources: { limits: { [key]: cards }, requests: { [key]: cards } } }
}

test('五个普通容器各一张，超过三张上限时阻止提交，减到三张只提示剩余额度', () => {
  const t = template()
  t.spec.containers = Array.from({ length: 5 }, (_, i) => gpuContainer('c' + i, 1))
  const demand = () => workloadGpuDemand(t, quota, 'deployment')
  assert.equal(demand()?.perPod, 5)
  assert.match(demand()!.error, /上限为 3 张，已超出 2 张/)
  assert.equal(demand()?.warning, '')
  t.spec.containers.splice(3)
  assert.equal(demand()?.error, '')
  assert.match(demand()!.warning, /剩余配额 2 张/)
  t.spec.containers.pop()
  assert.equal(demand()?.warning, '')
})

test('副本数参与总量校验，缩到零时不占配额，DaemonSet 只检查单个 Pod', () => {
  const t = template()
  t.spec.containers[0]!.resources = { limits: { [key]: 2 } }
  const demand = workloadGpuDemand(t, quota, 'statefulset', 2)!
  assert.equal(demand.total, 4)
  assert.match(demand.error, /已超出 1 张/)
  const zero = workloadGpuDemand(t, { ...quota, remaining: 0 }, 'deployment', 0)!
  assert.equal(zero.total, 0)
  assert.equal(zero.error + zero.warning, '')
  const ds = workloadGpuDemand(t, quota, 'daemonset', 5)!
  assert.equal(ds.total, 2)
  assert.equal(ds.error, '')
  assert.match(ds.summary, /每个节点/)
})

test('初始化阶段按并发峰值计算，常驻初始化容器从启动后持续占用', () => {
  const t = template()
  t.spec.containers = [gpuContainer('main', 2)]
  t.spec.initContainers = [gpuContainer('prepare', 3), gpuContainer('sidecar', 1, 'Always')]
  const demand = () => workloadGpuDemand(t, quota, 'deployment', 1)!
  assert.equal(demand().perPod, 3)
  assert.equal(demand().error, '')
  t.spec.initContainers.reverse()
  assert.equal(demand().perPod, 4)
  assert.ok(demand().error)
  t.spec.initContainers.pop()
  assert.equal(demand().perPod, 3)
  t.spec.containers = [{ name: 'main' }]
  assert.equal(demand().perPod, 1)
  t.spec.initContainers = []
  assert.equal(demand(), null)
})

test('编辑自身占卡的工作负载只提示旧副本占用，扩容超限仍拦截', () => {
  const t = template()
  t.spec.containers = [gpuContainer('main', 1)]
  const current = workloadGpuDemand(t, base, 'deployment', 1, true)!
  assert.match(current.warning, /现有副本/)
  assert.equal(current.error, '')
  assert.ok(workloadGpuDemand(t, base, 'deployment', 2, true)?.error)
  assert.equal(workloadGpuDemand(t, base, 'deployment', 0, true)?.warning, '')
})

test('仅剩余额度未知时不拦截，仍按上限检查，未选规格时不展示汇总', () => {
  const t = template()
  t.spec.containers = [gpuContainer('main', 1)]
  const unknown = { ...quota, remaining: null }
  assert.equal(workloadGpuDemand(t, unknown, 'deployment')?.warning, '')
  assert.ok(workloadGpuDemand(t, unknown, 'deployment', 4)?.error)
  assert.equal(workloadGpuDemand(t, undefined, 'deployment'), null)
  assert.equal(workloadGpuDemand(null, quota, 'deployment'), null)
})
