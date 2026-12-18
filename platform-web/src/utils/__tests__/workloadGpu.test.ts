import { test } from 'node:test'
import assert from 'node:assert/strict'
import { applyGpuPlacement, changeGpuKey, gpuQuantityError, readGpuDraft } from '../workloadGpu.ts'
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
  assert.deepEqual(readGpuDraft(t),{id:base.specId,key})
  const other = 'deviceclass.resource.kubernetes.io/other'
  changeGpuKey(t,key,other)
  assert.deepEqual(spec.containers[0]!.resources.limits,{cpu:2,[other]:1})
  changeGpuKey(t,other,undefined)
  assert.deepEqual(readGpuDraft(t),{id:''})
  assert.deepEqual(spec.containers[0]!.resources.limits,{cpu:2})
  assert.throws(() => applyGpuPlacement(t,{...base,resourceKey:other}))
})
test('direct DRA quantities must be positive integers', () => {
  assert.ok(gpuQuantityError({limits:{[key]:0}},key))
  assert.ok(gpuQuantityError({limits:{[key]:1},requests:{[key]:2}},key))
  assert.equal(gpuQuantityError({limits:{[key]:2}},key),'')
})
